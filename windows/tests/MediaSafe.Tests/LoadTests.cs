using System.Diagnostics;
using System.Security.Cryptography;
using MediaSafe.Crypto;
using MediaSafe.Fakes;
using MediaSafe.Ui;
using MediaSafe.Vault;
using Xunit.Abstractions;

namespace MediaSafe.Tests;

/// <summary>Архив, в котором тысячи снимков: окно не должно задумываться.</summary>
public sealed class LoadTests(ITestOutputHelper output) : LabTests
{
    [Fact]
    public async Task Thousands_of_items_do_not_slow_the_window_down()
    {
        const int count = 20_000;
        var (device, chat) = await NewArchive();
        // Таких файлов на сервере нет, и сверка с ним стёрла бы их из каталога.
        await Until(() => device.Archive(chat).IsComplete, "группа просмотрена");
        Cloud.Online = false;
        device.Td.SetOnline(false);
        await Until(() => !device.Engine.Account.Online.Value, "связи нет");
        var random = new Random(7);
        var categories = Enumerable.Range(0, 40).Select(number => new CategoryCard { Id = DocName.NewId(), Name = $"Категория {number}", Order = number }).ToList();
        var clock = Stopwatch.StartNew();
        device.Engine.Catalog.Change(chat.ChatId, archive =>
        {
            foreach (var category in categories) archive = archive.With(category, DocName.Card(DocName.NewId()).ToString());
            var files = archive.Files.ToBuilder();
            for (var number = 0; number < count; number++)
            {
                var item = new ItemCard { Id = DocName.NewId(), Name = $"Фото {number}.jpg", Type = ItemType.Photo, Size = random.Next(100_000, 5_000_000), Category = categories[number % 40].Id, Comment = number % 3 == 0 ? $"у дорожки {number % 500}" : "", Created = new DateTimeOffset(2025, 1, 1, 0, 0, 0, TimeSpan.Zero).AddMinutes(random.Next(1_000_000)) };
                var card = DocName.Card(DocName.NewId()).ToString();
                archive = archive.With(item, card);
                files[DocName.Data(item.Id, 0).ToString()] = number * 2 + 10;
                files[card] = number * 2 + 11;
            }
            return archive with { Files = files.ToImmutable(), IsComplete = true };
        });
        Say("каталог в памяти");
        device.Engine.Catalog.Save();
        Say("запись каталога");
        var done = new TaskCompletionSource();
        var screen = new Thread(() =>
        {
            try
            {
                var shell = new ShellModel(device.Engine, new Themes(device.Engine.Options, () => false), _ => { }, (_, _) => { });
                Say("первый показ");
                for (var turn = 0; turn < 20; turn++) shell.Refresh();
                Assert.InRange(clock.ElapsedMilliseconds, 0, 200);
                Say("20 обновлений без перемен");
                shell.Search = "дорожки 123";
                Say($"поиск, найдено {shell.About}");
                shell.Search = "";
                Say("снова всё");
                shell.Place = shell.Places.OfType<CategoryRow>().Skip(5).First();
                Say($"категория, {shell.About}");
                Assert.True(shell.IsFeed);
                shell.Place = shell.Places[0];
                Say("снова вся группа");
                shell.OpenGalleryCommand.Execute(MediaSafe.Storage.Section.Photos);
                Say($"галерея, рядов {shell.Gallery.Rows.Count}");
                done.SetResult();
            }
            catch (Exception e)
            {
                done.SetException(e);
            }
        }) { IsBackground = true };
        screen.SetApartmentState(ApartmentState.STA);
        screen.Start();
        await done.Task;
        clock.Restart();
        device.Engine.Lock();
        Say("блокировка");
        device.Engine.Keys.Unlock(Device.Password);
        Say("открытие паролем");
        Assert.Equal(count, device.Archive(chat).Items.Count);

        void Say(string what)
        {
            output.WriteLine($"{what}: {clock.ElapsedMilliseconds} мс");
            clock.Restart();
        }
    }

    /// <summary>Настоящий файл больше двух гигабайт и настоящий размер части. Долго, поэтому по просьбе: BIG=1.</summary>
    [Fact]
    public async Task A_file_of_more_than_two_gigabytes_goes_in_two_parts()
    {
        if (Environment.GetEnvironmentVariable("BIG") != "1") return;
        const long size = 2_200_000_000;
        var path = Path.Combine(Home, "Большое видео.mp4");
        var random = new Random(5);
        var portion = new byte[1 << 22];
        using var straight = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        await using (var file = File.Create(path))
            for (long done = 0; done < size; done += portion.Length)
            {
                random.NextBytes(portion);
                var part = portion.AsSpan(0, (int)Math.Min(portion.Length, size - done));
                file.Write(part);
                straight.AppendData(part);
            }
        var chat = Cloud.AddChat("Мой архив");
        var device = await NewDevice(partSize: SealedFormat.PartSize);
        device.Engine.Keys.Create(Device.Password);
        await device.Connect(chat);
        var clock = Stopwatch.StartNew();
        var video = await Pack(device, chat, path);
        Say("шифрование");
        await Until(() => device.Engine.Outbox.Items.IsEmpty, "отправлено", seconds: 90);
        Say("отправка на учебный сервер");
        Assert.Equal((2, 3, size), (video.Parts, chat.Messages.Count, video.Size));

        device.Engine.Cache.Clear();
        await using var reader = device.Engine.Originals.Open(chat.ChatId, video);
        // Место, где кончается первая часть и начинается вторая.
        var seam = new byte[2000];
        var expected = new byte[2000];
        await using (var file = File.OpenRead(path))
        {
            file.Position = reader.Position = SealedFormat.PartSize - 1000;
            file.ReadExactly(expected);
        }
        reader.ReadExactly(seam);
        Assert.Equal(expected, seam);
        Say("чтение на стыке частей");
        reader.Position = 0;
        using var back = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        for (int read; (read = reader.Read(portion)) > 0;) back.AppendData(portion, 0, read);
        Assert.Equal(straight.GetHashAndReset(), back.GetHashAndReset());
        Say("скачивание и расшифровка целиком");
        output.WriteLine($"память программы: {Process.GetCurrentProcess().PeakWorkingSet64 >> 20} МБ в пике");

        void Say(string what)
        {
            output.WriteLine($"{what}: {clock.ElapsedMilliseconds} мс");
            clock.Restart();
        }
    }
}
