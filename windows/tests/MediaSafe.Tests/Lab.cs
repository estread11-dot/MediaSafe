using System.Diagnostics;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using MediaSafe.Crypto;
using MediaSafe.Fakes;
using MediaSafe.Media;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Vault;
using MediaSafe.Work;

namespace MediaSafe.Tests;

/// <summary>Часы, которые идут быстрее настоящих: тест не ждёт минутами то, что программа ждёт минутами.</summary>
public sealed class FastTime(double factor = 30) : TimeProvider
{
    private readonly long start = Stopwatch.GetTimestamp();
    private readonly DateTimeOffset origin = DateTimeOffset.UtcNow;

    public override DateTimeOffset GetUtcNow() => origin + Stopwatch.GetElapsedTime(start) * factor;
    public override long GetTimestamp() => start + (long)((Stopwatch.GetTimestamp() - start) * factor);

    public override ITimer CreateTimer(TimerCallback callback, object? state, TimeSpan dueTime, TimeSpan period) => base.CreateTimer(callback, state, Scale(dueTime), Scale(period));

    private TimeSpan Scale(TimeSpan span) => span <= TimeSpan.Zero ? span : TimeSpan.FromMilliseconds(Math.Max(1, span.TotalMilliseconds / factor));
}

/// <summary>Вместо шифрования Windows переворачивает запись: видно, что открытым текстом ничего не пишется.</summary>
public sealed class ReversingCipher : ICipher
{
    public byte[] Protect(byte[] data) => [.. data.Reverse()];
    public byte[]? Unprotect(byte[] data) => [.. data.Reverse()];
}

public sealed class OfficialScheme : ISchemeCheck
{
    public void Request(JsonElement request) => TdScheme.CheckRequest(request);
    public void Update(JsonElement update) => TdScheme.CheckUpdate(update);
    public void Answer(string function, JsonElement answer) => TdScheme.CheckAnswer(function, answer);
}

/// <summary>Вместо средств Windows решает по расширению. Настоящее чтение проверяется отдельно.</summary>
public sealed class PlainProbe : IMediaProbe
{
    public static byte[] Thumb { get; } = Encoding.UTF8.GetBytes("ОТКРЫТАЯ МИНИАТЮРА");

    public Task<MediaFacts> Look(string path, CancellationToken stop) => Task.FromResult(Path.GetExtension(path) switch
    {
        ".jpg" => new MediaFacts { Type = ItemType.Photo, Mime = "image/jpeg", Width = 4000, Height = 3000, Thumb = Thumb },
        ".mp4" => new MediaFacts { Type = ItemType.Video, Mime = "video/mp4", Width = 1920, Height = 1080, Seconds = 12.5, Thumb = Thumb },
        ".mp3" => new MediaFacts { Type = ItemType.Audio, Mime = "audio/mpeg", Seconds = 100 },
        _ => new MediaFacts(),
    });
}

/// <summary>Страница выпусков на GitHub. Пока на неё ничего не выложили, отвечает, что её нет.</summary>
public sealed class FakeWeb : HttpMessageHandler
{
    private readonly ECDsa signer = ECDsa.Create(ECCurve.NamedCurves.nistP256);

    public string Key => Convert.ToBase64String(signer.ExportSubjectPublicKeyInfo());
    public Dictionary<string, byte[]> Pages { get; } = [];
    public List<string> Asked { get; } = [];
    public bool IsOnline { get; set; } = true;

    /// <summary>Выкладывает выпуск: описание с подписью и сам установщик.</summary>
    public void Publish(string version, byte[] setup, string file = "MediaSafe-Setup.exe", params string[] notes)
    {
        var release = JsonSerializer.SerializeToUtf8Bytes(new { version, date = "2027-01-02", notes, windows = new { file, size = setup.Length, sha256 = Convert.ToHexStringLower(SHA256.HashData(setup)) }, android = new { file = "MediaSafe.apk", size = 1, sha256 = "00", code = 5 } });
        Post(release, signer.SignData(release, HashAlgorithmName.SHA256, DSASignatureFormat.Rfc3279DerSequence));
        Pages[$"{Updates.Page}/download/v{version}/{file}"] = setup;
    }

    public void Post(byte[] release, byte[] signature) => Pages[$"{Updates.Page}/latest/download/update.json"] = JsonSerializer.SerializeToUtf8Bytes(new { release, signature });

    protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken stop)
    {
        lock (Asked) Asked.Add(request.RequestUri!.ToString());
        if (!IsOnline) throw new HttpRequestException("Нет сети");
        return Task.FromResult(Pages.TryGetValue(request.RequestUri!.ToString(), out var page) ? new HttpResponseMessage { Content = new ByteArrayContent(page) } : new HttpResponseMessage(System.Net.HttpStatusCode.NotFound));
    }
}

/// <summary>Устройство с программой: своя папка, а сервер общий.</summary>
public sealed class Device : IAsyncDisposable
{
    public const string Password = "пароль этого устройства";

    private readonly TimeProvider time;
    private readonly long partSize;
    private readonly List<FakeTdlib> started = [];

    public Device(FakeCloud cloud, string folder, TimeProvider time, long partSize = 3_000_000)
    {
        (Cloud, Folder, this.time, this.partSize) = (cloud, folder, time, partSize);
    }

    public FakeCloud Cloud { get; }
    public string Folder { get; }
    public FakeTdlib Td { get; private set; } = null!;
    public Engine Engine { get; private set; } = null!;

    /// <summary>Страница выпусков. В настоящую сеть проверки не ходят.</summary>
    public FakeWeb Web { get; init; } = new();

    /// <summary>Чем узнавать, что за файл. Обычно проверкам хватает расширения, но для картинок на экране нужен настоящий.</summary>
    public IMediaProbe Probe { get; init; } = new PlainProbe();

    public async Task Start()
    {
        Td = new FakeTdlib(Cloud, new OfficialScheme());
        started.Add(Td);
        Engine = new Engine(new AppPaths(Folder), Td, Probe, new ReversingCipher(), time, partSize, cost: new PasswordCost(8 * 1024, 1, 1), updates: options => new Updates(Path.Combine(Folder, "update"), options, time, Web, new Version(1, 6), Web.Key));
        Engine.Secrets.Update(known => known with { ApiId = 1, ApiHash = "a" });
        Engine.Start();
        await Engine.Account.State.When(state => state is SignIn.Ready).WaitAsync(TimeSpan.FromSeconds(10));
    }

    /// <summary>Внезапная смерть программы: на диске остаётся ровно то, что было записано к этому мигу.</summary>
    public async Task Crash()
    {
        Td.Kill();
        await Engine.Vanish();
    }

    public async Task Connect(FakeChat chat) => Engine.Connect((await Engine.Chats.Find(chat.ChatId))!);

    public async Task<PackResult> Pack(FakeChat chat, string path, Draft draft, Action<long>? progress = null, CancellationToken stop = default)
    {
        using var key = Engine.Keys.Lease()!;
        return await Engine.Packer.Pack(key, chat.ChatId, path, draft, Engine.Twins.Remember(), progress ?? (_ => { }), stop);
    }

    public Archive Archive(FakeChat chat) => Engine.Catalog.Find(chat.ChatId)!;
    public ItemCard? Item(FakeChat chat, string name) => Archive(chat).Items.Values.Select(held => held.Card).FirstOrDefault(card => card.Name == name);

    public byte[] Read(FakeChat chat, ItemCard item)
    {
        using var reader = Engine.Originals.Open(chat.ChatId, item);
        var data = new MemoryStream();
        reader.CopyTo(data);
        return data.ToArray();
    }

    public async ValueTask DisposeAsync()
    {
        if (Engine is not null) await Engine.Vanish();
        foreach (var td in started) Assert.Null(td.Mismatch);
    }
}

/// <summary>Сервер и любое число устройств. Всё лежит во временной папке и исчезает вместе с тестом.</summary>
public abstract class LabTests : IAsyncLifetime
{
    private readonly FastTime time = new();
    private readonly List<Device> devices = [];

    protected LabTests() => Cloud = new FakeCloud(Path.Combine(Home, "server"), time) { SignedIn = true };

    protected string Home { get; } = Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), "safe-" + Guid.NewGuid().ToString("n")[..8])).FullName;
    private protected FakeCloud Cloud { get; }

    public Task InitializeAsync() => Task.CompletedTask;

    public async Task DisposeAsync()
    {
        foreach (var device in devices) await device.DisposeAsync();
        for (var attempt = 0; ; attempt++)
        {
            try
            {
                Directory.Delete(Home, recursive: true);
                return;
            }
            catch (Exception e) when (attempt < 30 && e is IOException or UnauthorizedAccessException)
            {
                await Task.Delay(50);
            }
        }
    }

    private protected async Task<Device> NewDevice(string name = "компьютер", FakeCloud? cloud = null, long partSize = 3_000_000, IMediaProbe? probe = null)
    {
        var device = new Device(cloud ?? Cloud, Path.Combine(Home, name), time, partSize) { Probe = probe ?? new PlainProbe() };
        devices.Add(device);
        await device.Start();
        return device;
    }

    /// <summary>Устройство с новым архивом и подключённой группой.</summary>
    private protected async Task<(Device Device, FakeChat Chat)> NewArchive()
    {
        var chat = Cloud.AddChat("Мой архив");
        var device = await NewDevice();
        device.Engine.Keys.Create(Device.Password);
        await device.Connect(chat);
        return (device, chat);
    }

    /// <summary>Программа работает, и файл может быть занят или уже исчезнуть. Занятый надо дождаться, а не пропустить.</summary>
    private protected static byte[] Contents(string file)
    {
        for (var attempt = 0; ; attempt++)
            try
            {
                return File.ReadAllBytes(file);
            }
            catch (Exception e) when (e is FileNotFoundException or DirectoryNotFoundException)
            {
                return [];
            }
            catch (IOException) when (attempt < 100)
            {
                Thread.Sleep(20);
            }
    }

    /// <summary>Файл с узнаваемым содержимым: по нему видно, если на диск или на сервер попало что-то открытое.</summary>
    private protected string Source(string name, int size = 200_000)
    {
        var path = Path.Combine(Directory.CreateDirectory(Path.Combine(Home, "исходные")).FullName, name);
        File.WriteAllBytes(path, Content(name, size));
        return path;
    }

    private protected static byte[] Content(string name, int size)
    {
        var line = Encoding.UTF8.GetBytes($"СОВЕРШЕННО ОТКРЫТЫЕ ДАННЫЕ {name} ");
        var data = new byte[size];
        for (var i = 0; i < size; i++) data[i] = line[i % line.Length];
        for (var i = 0; i < size; i += 1000) data[i] = (byte)(i / 1000);
        return data;
    }

    private protected static async Task<ItemCard> Pack(Device device, FakeChat chat, string path, string category = "", string comment = "") =>
        Assert.IsType<PackResult.Packed>(await device.Pack(chat, path, new Draft(Path.GetFileName(path), category, comment))).Item;

    private protected static async Task Until(Func<bool> ready, string what, int seconds = 15)
    {
        var clock = Stopwatch.StartNew();
        while (!ready())
        {
            if (clock.Elapsed > TimeSpan.FromSeconds(seconds)) Assert.Fail($"Не дождались: {what}");
            await Task.Delay(10);
        }
    }

    private protected static Task Sent(Device device) => Until(() => device.Engine.Outbox.Items.IsEmpty, "очередь отправлена");
}
