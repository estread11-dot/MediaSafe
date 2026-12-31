using System.Diagnostics;
using System.Net;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Text.RegularExpressions;
using MediaSafe.Storage;

namespace MediaSafe.Work;

/// <summary>Один файл выпуска.</summary>
public sealed record ReleaseFile
{
    public string File { get; set; } = "";
    public long Size { get; set; }
    public string Sha256 { get; set; } = "";
}

/// <summary>Новая версия и что в ней нового.</summary>
public sealed record Release
{
    public string Version { get; set; } = "";
    public string[] Notes { get; set; } = [];
    public ReleaseFile? Windows { get; set; }
}

/// <summary>Описание выпуска в том виде, в котором оно лежит в сети: само описание и подпись под ним.</summary>
public sealed record SignedRelease
{
    public byte[] Release { get; set; } = [];
    public byte[] Signature { get; set; } = [];
}

[JsonSourceGenerationOptions(PropertyNamingPolicy = JsonKnownNamingPolicy.CamelCase)]
[JsonSerializable(typeof(Release))]
[JsonSerializable(typeof(SignedRelease))]
internal sealed partial class UpdatesJson : JsonSerializerContext;

/// <summary>Обновление подделано, испорчено или предназначено не для этой программы.</summary>
public sealed class UpdateBrokenException() : Exception("Обновление не прошло проверку");

/// <summary>
/// Узнаёт о новых версиях и ставит их. Описание выпуска подписано ключом, который есть только у того, кто собирает
/// программу, поэтому чужое обновление не встанет, даже если кто-то подменит файлы на GitHub. Сама программа ничего не
/// ставит: только когда пользователь нажмёт «Обновить».
/// </summary>
public sealed partial class Updates : IDisposable
{
    public const string Page = "https://github.com/estread11-dot/MediaSafe/releases";

    /// <summary>Открытая половина ключа, которым подписаны выпуски.</summary>
    public const string OwnKey = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEolsjKgWBFLYRMcJ0O8swbn+55FfTciP00undZfheM0gFIS7iOfxl0RoyZCnDPkxNp6aNje2KveATu8P9SGMMMg==";

    private const int LargestNote = 256 << 10;
    private const long Largest = 1L << 30;

    private static readonly TimeSpan Start = TimeSpan.FromSeconds(20), Every = TimeSpan.FromHours(12), Patience = TimeSpan.FromSeconds(30);

    private readonly string folder;
    private readonly HttpClient web;
    private readonly OptionsStore options;
    private readonly TimeProvider time;
    private readonly Version current;
    private readonly byte[] key;

    /// <param name="folder">Куда скачивать. Старое из неё стирается.</param>
    /// <param name="options">Настройки: проверять ли самой.</param>
    /// <param name="time">Часы.</param>
    /// <param name="handler">Сеть. Другая нужна только тестам.</param>
    /// <param name="current">Номер этой версии. Другой нужен только тестам.</param>
    /// <param name="key">Ключ для проверки подписи. Другой нужен только тестам.</param>
    public Updates(string folder, OptionsStore options, TimeProvider time, HttpMessageHandler? handler = null, Version? current = null, string key = OwnKey)
    {
        (this.folder, this.options, this.time) = (folder, options, time);
        this.current = Whole(current ?? typeof(Updates).Assembly.GetName().Version!);
        this.key = Convert.FromBase64String(key);
        web = new HttpClient(handler ?? new SocketsHttpHandler { AutomaticDecompression = DecompressionMethods.All }) { Timeout = Timeout.InfiniteTimeSpan };
        // GitHub требует назваться. О пользователе здесь ничего нет.
        web.DefaultRequestHeaders.UserAgent.ParseAdd("MediaSafe");
    }

    /// <summary>Новая версия. Null, если её нет или о ней ещё не узнали.</summary>
    public Release? Found { get; private set; }

    /// <summary>Растёт, когда узнаётся что-то новое.</summary>
    public int Version { get; private set; }

    /// <summary>Установщик запущен: программе пора закрыться.</summary>
    public event Action? Launched;

    /// <summary>Чем запускать установщик. Другое нужно только тестам.</summary>
    internal Action<string, string> Runner { get; set; } = (path, arguments) => Process.Start(new ProcessStartInfo(path, arguments) { UseShellExecute = false })?.Dispose();

    /// <summary>Раз в полдня смотрит, нет ли новой версии, если это разрешено.</summary>
    public async Task Run(CancellationToken stop)
    {
        Sweep();
        await Task.Delay(Start, time, stop).ConfigureAwait(ConfigureAwaitOptions.SuppressThrowing);
        while (!stop.IsCancellationRequested)
        {
            if (options.Current.CheckUpdates)
            {
                try
                {
                    await Check(stop).ConfigureAwait(false);
                }
                catch (Exception e) when (e is HttpRequestException or IOException or OperationCanceledException or UpdateBrokenException)
                {
                    // Нет связи или страница закрыта. Спросим в другой раз, беспокоить этим незачем.
                }
            }
            await Task.Delay(Every, time, stop).ConfigureAwait(ConfigureAwaitOptions.SuppressThrowing);
        }
    }

    /// <summary>Узнаёт, вышла ли новая версия.</summary>
    /// <returns>Она или null, если новее этой ничего нет.</returns>
    /// <exception cref="HttpRequestException">Нет связи, или страница выпусков закрыта.</exception>
    /// <exception cref="UpdateBrokenException">Описание подделано.</exception>
    public async Task<Release?> Check(CancellationToken stop = default)
    {
        using var patience = CancellationTokenSource.CreateLinkedTokenSource(stop);
        patience.CancelAfter(Patience);
        using var answer = await web.GetAsync($"{Page}/latest/download/update.json", HttpCompletionOption.ResponseHeadersRead, patience.Token).ConfigureAwait(false);
        answer.EnsureSuccessStatusCode();
        await using var stream = await answer.Content.ReadAsStreamAsync(patience.Token).ConfigureAwait(false);
        var data = new byte[LargestNote];
        var size = await stream.ReadAtLeastAsync(data, LargestNote, throwOnEndOfStream: false, patience.Token).ConfigureAwait(false);
        var release = Open(data.AsSpan(0, size));
        var next = System.Version.TryParse(release.Version, out var number) && Whole(number) > current && release.Windows is not null ? release : null;
        if (next?.Version != Found?.Version) Version++;
        return Found = next;
    }

    /// <summary>Проверяет подпись и читает описание.</summary>
    private Release Open(ReadOnlySpan<byte> note)
    {
        try
        {
            var signed = JsonSerializer.Deserialize(note, UpdatesJson.Default.SignedRelease) ?? throw new UpdateBrokenException();
            using var check = ECDsa.Create();
            check.ImportSubjectPublicKeyInfo(key, out _);
            if (!check.VerifyData(signed.Release, signed.Signature, HashAlgorithmName.SHA256, DSASignatureFormat.Rfc3279DerSequence)) throw new UpdateBrokenException();
            return JsonSerializer.Deserialize(signed.Release, UpdatesJson.Default.Release) ?? throw new UpdateBrokenException();
        }
        catch (Exception e) when (e is JsonException or CryptographicException or FormatException)
        {
            throw new UpdateBrokenException();
        }
    }

    /// <summary>Скачивает установщик и сверяет его с подписанным описанием.</summary>
    /// <returns>Где он лежит.</returns>
    /// <exception cref="UpdateBrokenException">Скачалось не то, что обещано. Файл стёрт.</exception>
    public async Task<string> Download(Release release, Action<double> progress, CancellationToken stop)
    {
        if (release.Windows is not { Size: > 0 and <= Largest } file || !Plain().IsMatch(file.File) || !Plain().IsMatch(release.Version)) throw new UpdateBrokenException();
        Sweep();
        Directory.CreateDirectory(folder);
        var path = Path.Combine(folder, file.File);
        try
        {
            using var answer = await web.GetAsync($"{Page}/download/v{release.Version}/{file.File}", HttpCompletionOption.ResponseHeadersRead, stop).ConfigureAwait(false);
            answer.EnsureSuccessStatusCode();
            await using (var source = await answer.Content.ReadAsStreamAsync(stop).ConfigureAwait(false))
            await using (var target = new FileStream(path, FileMode.Create, FileAccess.Write, FileShare.None))
            {
                var buffer = new byte[1 << 16];
                long done = 0;
                for (int read; (read = await source.ReadAsync(buffer, stop).ConfigureAwait(false)) > 0;)
                {
                    if ((done += read) > file.Size) throw new UpdateBrokenException();
                    await target.WriteAsync(buffer.AsMemory(0, read), stop).ConfigureAwait(false);
                    progress((double)done / file.Size);
                }
            }
            using (Hold(path, file))
            {
            }
            return path;
        }
        catch
        {
            Sweep();
            throw;
        }
    }

    /// <summary>
    /// Запускает установщик. Он сам дождётся, пока программа закроется, и откроет новую. С последней проверки и до запуска
    /// файл держим открытым: подменить его в это время нельзя.
    /// </summary>
    public void Install(Release release, string path)
    {
        using (Hold(path, release.Windows!)) Runner(path, "/SILENT /SUPPRESSMSGBOXES /NORESTART /UPDATE=1");
        Launched?.Invoke();
    }

    /// <exception cref="UpdateBrokenException">Это не тот файл.</exception>
    private static FileStream Hold(string path, ReleaseFile file)
    {
        var held = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read);
        try
        {
            if (held.Length == file.Size && Convert.ToHexString(SHA256.HashData(held)).Equals(file.Sha256, StringComparison.OrdinalIgnoreCase)) return held;
        }
        catch
        {
            held.Dispose();
            throw;
        }
        held.Dispose();
        throw new UpdateBrokenException();
    }

    /// <summary>Стирает прежние установщики.</summary>
    private void Sweep()
    {
        try
        {
            if (Directory.Exists(folder)) Directory.Delete(folder, recursive: true);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            // Установщик ещё работает. Сотрётся в другой раз.
        }
    }

    private static Version Whole(Version version) => new(version.Major, version.Minor, Math.Max(0, version.Build));

    public void Dispose() => web.Dispose();

    [GeneratedRegex(@"^[A-Za-z0-9][A-Za-z0-9._-]*\z")]
    private static partial Regex Plain();
}
