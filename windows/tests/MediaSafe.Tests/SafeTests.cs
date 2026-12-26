using System.Text;
using MediaSafe.Crypto;
using MediaSafe.Fakes;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Vault;
using MediaSafe.Work;

namespace MediaSafe.Tests;

/// <summary>Проверки из задания, которые можно сделать без настоящего аккаунта.</summary>
public sealed class SecrecyTests : LabTests
{
    /// <summary>Всё, что не должно встретиться ни на сервере, ни на диске устройства.</summary>
    private static readonly string[] Secrets = ["СОВЕРШЕННО ОТКРЫТЫЕ", "ОТКРЫТАЯ МИНИАТЮРА", "Лиса у реки", "тайное место", "Лисы", "image/jpeg"];

    /// <summary>Программа работает, и файл может быть занят или уже исчезнуть. Занятый надо дождаться, а не пропустить.</summary>
    private static byte[] Contents(string file)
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

    private static void HasNothingOpen(string folder)
    {
        foreach (var file in Directory.EnumerateFiles(folder, "*", SearchOption.AllDirectories))
        {
            var text = Encoding.Latin1.GetString(Contents(file));
            foreach (var secret in Secrets)
            {
                Assert.False(text.Contains(Encoding.Latin1.GetString(Encoding.UTF8.GetBytes(secret))), $"«{secret}» лежит открыто в {Path.GetFileName(file)}");
                Assert.False(text.Contains(Encoding.Latin1.GetString(Encoding.Unicode.GetBytes(secret))), $"«{secret}» лежит открыто в {Path.GetFileName(file)}");
            }
        }
    }

    [Fact]
    public async Task Telegram_receives_only_sealed_files_with_random_names()
    {
        var (device, chat) = await NewArchive();
        device.Engine.Packer.Send(chat.ChatId, new CategoryCard { Id = DocName.NewId(), Name = "Лисы" }, []);
        var category = device.Archive(chat).LiveCategories.Single().Id;
        await Pack(device, chat, Source("Лиса у реки.jpg"), category, "тайное место");
        await Sent(device);

        Assert.Equal(3, chat.Messages.Count);
        Assert.All(chat.Messages, message => Assert.NotNull(DocName.Parse(message.Name)));
        // Карточка с названием уходит последней: раз она есть, есть и оригинал.
        Assert.True(DocName.Parse(chat.Messages[^1].Name)!.Value.IsCard);
        HasNothingOpen(Path.Combine(Home, "server"));

        var requests = device.Td.RequestsOf("sendMessage");
        Assert.All(requests, request =>
        {
            var content = request.Obj("input_message_content")!.Value;
            Assert.Equal("inputMessageDocument", content.Type());
            Assert.True(content.Obj("document")!.Value.Bool("disable_content_type_detection"));
            Assert.Null(content.Obj("document")!.Value.Obj("thumbnail"));
            Assert.Null(content.Obj("caption"));
        });
    }

    [Fact]
    public async Task Nothing_open_stays_on_the_disk_of_the_device()
    {
        var (device, chat) = await NewArchive();
        Cloud.FateOf = _ => new Fate.StopAt(1000);
        var item = await Pack(device, chat, Source("Лиса у реки.mp4", 7_000_000), comment: "тайное место");
        await Until(() => !Cloud.Parts.IsEmpty, "отправка началась");
        HasNothingOpen(device.Folder);
        Assert.Equal(Content("Лиса у реки.mp4", 7_000_000), device.Read(chat, item));
        device.Engine.Catalog.Save();
        HasNothingOpen(device.Folder);
        device.Engine.Lock();
        HasNothingOpen(device.Folder);
    }

    [Fact]
    public async Task When_locked_the_program_forgets_everything_but_keeps_uploading()
    {
        var (device, chat) = await NewArchive();
        Cloud.FateOf = _ => new Fate.StopAt(1000);
        var item = await Pack(device, chat, Source("Лиса у реки.jpg"));
        device.Engine.Lock();
        Assert.Empty(device.Engine.Catalog.All);
        Assert.Throws<InvalidOperationException>(() => device.Engine.Originals.Open(chat.ChatId, item));
        await device.Crash();

        // После перезапуска архив заперт, а очередь всё равно уходит: ключи ей не нужны.
        Cloud.FateOf = _ => new Fate.Arrive();
        await device.Start();
        await Sent(device);
        Assert.Equal((LockState.Locked, 2), (device.Engine.Keys.State, chat.Messages.Count));

        Assert.False(device.Engine.Keys.Unlock("чужой пароль"));
        Assert.Empty(device.Engine.Catalog.All);
        Assert.True(device.Engine.Keys.Unlock(Device.Password));
        await Until(() => device.Archive(chat).HasOriginal(item), "программа узнала, что всё отправлено");
        Assert.Equal(Content("Лиса у реки.jpg", 200_000), device.Read(chat, item));
    }
}

/// <summary>Второе устройство с ключом восстановления.</summary>
public sealed class SecondDeviceTests : LabTests
{
    private async Task<Device> Second(string key, string password)
    {
        var phone = await NewDevice("телефон");
        Assert.True(phone.Engine.Keys.Import(key, password, Device.Password));
        return phone;
    }

    [Fact]
    public async Task Restores_the_catalogue_and_opens_the_originals()
    {
        var (computer, chat) = await NewArchive();
        computer.Engine.Packer.Send(chat.ChatId, new CategoryCard { Id = DocName.NewId(), Name = "Лисы" }, []);
        var category = computer.Archive(chat).LiveCategories.Single().Id;
        await Pack(computer, chat, Source("Лиса у реки.jpg"), category, "у моста");
        await Pack(computer, chat, Source("Длинное видео.mp4", 7_000_000));
        for (var number = 0; number < 12; number++) await Pack(computer, chat, Source($"Документ {number}.txt", 3000 + number));
        await Sent(computer);

        var phone = await Second(computer.Engine.Keys.Export("пароль для переноса"), "пароль для переноса");
        await phone.Connect(chat);
        await Until(() => phone.Archive(chat).Items.Count == 14 && phone.Archive(chat).Categories.Count == 1, "каталог восстановлен");
        // Для каталога хватает карточек: сами материалы пока не скачаны.
        Assert.InRange(phone.Td.Fetched, 1, 15 * CardFile.Largest / 10);

        var fox = phone.Item(chat, "Лиса у реки.jpg")!;
        Assert.Equal(("у моста", "Лисы"), (fox.Comment, phone.Archive(chat).Categories[fox.Category].Card.Name));
        Assert.Equal(PlainProbe.Thumb, await phone.Engine.Synchronizer.ThumbOf(chat.ChatId, phone.Archive(chat).Items[fox.Id].File, default));
        Assert.Equal(Content("Лиса у реки.jpg", 200_000), phone.Read(chat, fox));
        Assert.Equal(Content("Длинное видео.mp4", 7_000_000), phone.Read(chat, phone.Item(chat, "Длинное видео.mp4")!));
    }

    [Fact]
    public async Task With_another_key_nothing_opens()
    {
        var (computer, chat) = await NewArchive();
        await Pack(computer, chat, Source("Лиса у реки.jpg"));
        await Sent(computer);
        var stranger = await NewDevice("чужое");
        stranger.Engine.Keys.Create("совсем другой архив");
        await stranger.Connect(chat);
        await Until(() => stranger.Engine.Synchronizer.Unreadable == 1, "карточка не открылась");
        Assert.Empty(stranger.Archive(chat).Items);

        var wrong = await NewDevice("с неверным паролем");
        Assert.False(wrong.Engine.Keys.Import(computer.Engine.Keys.Export("верный"), "неверный", Device.Password));
        Assert.Equal(LockState.Empty, wrong.Engine.Keys.State);
    }

    [Fact]
    public async Task Edits_and_new_items_appear_on_the_other_device_by_themselves()
    {
        var (computer, chat) = await NewArchive();
        var item = await Pack(computer, chat, Source("Лиса.jpg"));
        Assert.Equal(PlainProbe.Thumb.Length, item.Thumb);
        await Sent(computer);
        var phone = await Second(computer.Engine.Keys.Export("п"), "п");
        await phone.Connect(chat);
        await Until(() => phone.Item(chat, "Лиса.jpg") is not null, "материал виден на телефоне");

        await Pack(phone, chat, Source("Снимок с телефона.jpg"));
        await Until(() => computer.Item(chat, "Снимок с телефона.jpg") is not null, "снимок с телефона виден на компьютере");
        computer.Engine.Packer.Send(chat.ChatId, item with { Name = "Рыжая лиса.jpg", Comment = "новый комментарий" }, PlainProbe.Thumb);
        await Until(() => phone.Item(chat, "Рыжая лиса.jpg") is { Comment: "новый комментарий", Rev: 2 }, "правка видна на телефоне");
        Assert.Equal(2, phone.Archive(chat).Items.Count);

        // Правка из окна: миниатюра должна уцелеть, хотя её никто не передавал.
        await computer.Engine.Edit(chat.ChatId, item.Id, card => card with { Comment = "ещё раз" });
        await Until(() => phone.Item(chat, "Рыжая лиса.jpg") is { Comment: "ещё раз", Rev: 3 }, "вторая правка видна на телефоне");
        Assert.Equal(PlainProbe.Thumb, await phone.Engine.Synchronizer.ThumbOf(chat.ChatId, phone.Archive(chat).Items[item.Id].File, default));

        await computer.Engine.Erase(chat.ChatId, computer.Item(chat, "Рыжая лиса.jpg")!);
        await Until(() => phone.Archive(chat).Items.Count == 1, "удаление видно на телефоне");
        // От удалённого материала не осталось ни оригинала, ни карточек с прежними названиями.
        Assert.Equal(2, chat.Messages.Count);
    }

    [Fact]
    public async Task What_was_deleted_while_the_program_was_closed_disappears()
    {
        var (computer, chat) = await NewArchive();
        await Pack(computer, chat, Source("Лиса.jpg"));
        await Pack(computer, chat, Source("Волк.jpg"));
        await Sent(computer);
        computer.Engine.Catalog.Save();
        await computer.Crash();
        foreach (var message in chat.Messages.Take(2).ToList()) Cloud.Delete(chat, message.Id);
        await computer.Start();
        computer.Engine.Options.Update(options => options with { CheckedAt = default });
        computer.Engine.Keys.Unlock(Device.Password);
        await Until(() => computer.Archive(chat).Items.Count == 1, "удалённое исчезло из каталога");
        Assert.NotNull(computer.Item(chat, "Волк.jpg"));
    }
}

/// <summary>Обрывы связи и сбои: ничего не теряется и не раздваивается.</summary>
public sealed class DeliveryTests : LabTests
{
    [Fact]
    public async Task After_a_lost_answer_the_file_is_found_and_not_sent_again()
    {
        var (device, chat) = await NewArchive();
        Cloud.FateOf = _ => new Fate.LoseAnswer();
        await Pack(device, chat, Source("Лиса.jpg"));
        await Until(() => chat.Messages.Count == 1, "оригинал дошёл, ответ потерялся");
        await device.Crash();
        Cloud.FateOf = _ => new Fate.Arrive();
        await device.Start();
        await Sent(device);
        Assert.Equal(2, chat.Messages.Count);
        Assert.Equal(2, chat.Messages.Select(message => message.Name).Distinct().Count());
    }

    [Fact]
    public async Task A_broken_upload_continues_from_the_same_place()
    {
        var (device, chat) = await NewArchive();
        Cloud.FateOf = _ => new Fate.StopAt(150_000);
        await Pack(device, chat, Source("Лиса.mp4", 400_000));
        await Until(() => Cloud.Parts.Values.Contains(150_000), "часть файла на сервере");
        await device.Crash();
        Cloud.FateOf = _ => new Fate.Arrive();
        await device.Start();
        device.Engine.Keys.Unlock(Device.Password);
        await Sent(device);
        Assert.Equal(Content("Лиса.mp4", 400_000), device.Read(chat, device.Item(chat, "Лиса.mp4")!));
        Assert.Equal(2, chat.Messages.Count);
    }

    [Fact]
    public async Task Without_internet_everything_waits_and_then_goes()
    {
        var (device, chat) = await NewArchive();
        Cloud.Online = false;
        device.Td.SetOnline(false);
        await Until(() => !device.Engine.Account.Online.Value, "программа узнала, что связи нет");
        for (var number = 0; number < 5; number++) await Pack(device, chat, Source($"Снимок {number}.jpg"));
        await Until(() => device.Engine.Uploader.View.Phase == UploadPhase.Offline, "программа видит, что связи нет");
        Assert.Empty(chat.Messages);
        Assert.Equal(Content("Снимок 3.jpg", 200_000), device.Read(chat, device.Item(chat, "Снимок 3.jpg")!));
        Cloud.Online = true;
        device.Td.SetOnline(true);
        await Sent(device);
        Assert.Equal(10, chat.Messages.Count);
    }

    [Fact]
    public async Task Refusals_and_requests_to_wait_lose_nothing()
    {
        var (device, chat) = await NewArchive();
        var tries = 0;
        Cloud.FateOf = _ => ++tries switch
        {
            1 => new Fate.Refuse(429, "Too Many Requests: retry after 5", RetryAfter: 5),
            2 => new Fate.Refuse(500, "Internal"),
            3 => new Fate.Cut(100),
            _ => new Fate.Arrive(),
        };
        var item = await Pack(device, chat, Source("Лиса.jpg"));
        await Until(() => tries == 3 && device.Engine.Uploader.TroubleOf(device.Engine.Outbox.Items[0].Id) is not null, "сервер сохранил файл не целиком");
        Assert.Single(device.Engine.Outbox.Items);
        lock (Cloud.Gate) Cloud.Delete(chat, chat.Messages[0].Id);
        device.Engine.Uploader.Retry();
        await Sent(device);
        Assert.Equal(Content("Лиса.jpg", 200_000), device.Read(chat, item));
    }

    [Fact]
    public async Task The_same_file_is_not_added_twice()
    {
        var (device, chat) = await NewArchive();
        await Pack(device, chat, Source("Лиса.jpg"));
        var copy = Path.Combine(Home, "копия.jpg");
        File.Copy(Source("Лиса.jpg"), copy);
        var twin = Assert.IsType<PackResult.Duplicate>(await device.Pack(chat, copy, new Draft("копия.jpg")));
        Assert.Equal(new Twin(device.Item(chat, "Лиса.jpg")!.Id, IsSure: true), twin.Twin);
        await Sent(device);
        Assert.Equal(2, chat.Messages.Count);
        await Until(() => !Directory.EnumerateFileSystemEntries(Path.Combine(device.Folder, "queue")).Any(), "от очереди ничего не осталось");
    }

    [Fact]
    public async Task An_interrupted_packing_leaves_no_trace()
    {
        var (device, chat) = await NewArchive();
        using var stop = new CancellationTokenSource();
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => device.Pack(chat, Source("Лиса.mp4", 8_000_000), new Draft("Лиса.mp4"), done => { if (done > 2_000_000) stop.Cancel(); }, stop.Token));
        Assert.Empty(device.Archive(chat).Items);
        await Until(() => !Directory.EnumerateFileSystemEntries(Path.Combine(device.Folder, "queue")).Any(), "от очереди ничего не осталось");
        Assert.True(File.Exists(Path.Combine(Home, "исходные", "Лиса.mp4")));
    }
}

/// <summary>Просмотр с перемоткой и кеш.</summary>
public sealed class ViewingTests : LabTests
{
    /// <summary>Устройство, которое само ничего не отправляло: всё ему придётся брать из Telegram.</summary>
    private async Task<(Device Phone, FakeChat Chat, ItemCard Item)> Viewer(string name, int size)
    {
        var (computer, chat) = await NewArchive();
        await Pack(computer, chat, Source(name, size));
        await Sent(computer);
        var phone = await NewDevice("телефон");
        phone.Engine.Keys.Import(computer.Engine.Keys.Export("п"), "п", Device.Password);
        await phone.Connect(chat);
        await Until(() => phone.Item(chat, name) is not null, "каталог");
        return (phone, chat, phone.Item(chat, name)!);
    }

    [Fact]
    public async Task Only_the_needed_pieces_are_downloaded()
    {
        var (phone, chat, item) = await Viewer("Видео.mp4", 24_000_000);
        var before = phone.Td.Fetched;
        using (var reader = phone.Engine.Originals.Open(chat.ChatId, item))
        {
            Assert.Equal(24_000_000, reader.Length);
            reader.Position = 20_000_000;
            var part = new byte[1000];
            reader.ReadExactly(part);
            Assert.Equal(Content("Видео.mp4", 24_000_000)[20_000_000..20_001_000], part);
            await Task.Delay(300);
        }
        // Заголовок части, сам кусок и три куска впрок, а не все двадцать четыре.
        Assert.InRange(phone.Td.Fetched - before, 1, 6 * SealedFormat.Segment);
    }

    [Fact]
    public async Task A_second_viewing_works_from_the_sealed_copy_without_internet()
    {
        var (phone, chat, item) = await Viewer("Видео.mp4", 5_000_000);
        Assert.Equal(Content("Видео.mp4", 5_000_000), phone.Read(chat, item));
        Cloud.Online = false;
        phone.Td.SetOnline(false);
        Assert.Equal(Content("Видео.mp4", 5_000_000), phone.Read(chat, item));

        // Очистка кеша ничего не трогает в Telegram: после неё материал просто скачивается снова.
        var messages = chat.Messages.Count;
        phone.Engine.Cache.Clear();
        Assert.Equal(0, phone.Engine.Cache.Size);
        Cloud.Online = true;
        phone.Td.SetOnline(true);
        Assert.Equal(Content("Видео.mp4", 5_000_000), phone.Read(chat, item));
        Assert.Equal(messages, chat.Messages.Count);
    }

    [Fact]
    public async Task A_spoiled_local_copy_is_downloaded_again_and_a_spoiled_original_is_never_shown()
    {
        var (phone, chat, item) = await Viewer("Снимок.jpg", 2_500_000);
        Assert.Equal(Content("Снимок.jpg", 2_500_000), phone.Read(chat, item));
        void Spoil(string path)
        {
            var data = File.ReadAllBytes(path);
            data[data.Length / 2] ^= 1;
            File.WriteAllBytes(path, data);
        }

        foreach (var file in Directory.EnumerateFiles(Path.Combine(phone.Folder, "cache"), "*", SearchOption.AllDirectories)) Spoil(file);
        Assert.Equal(Content("Снимок.jpg", 2_500_000), phone.Read(chat, item));

        // Испорчен один заголовок, а читать начинают с середины.
        var first = Directory.EnumerateFiles(Path.Combine(phone.Folder, "cache"), "*-0.0", SearchOption.AllDirectories).Single();
        var header = File.ReadAllBytes(first);
        header[20] ^= 1;
        File.WriteAllBytes(first, header);
        using (var reader = phone.Engine.Originals.Open(chat.ChatId, item))
        {
            reader.Position = 2_000_000;
            Assert.Equal(Content("Снимок.jpg", 2_500_000)[2_000_000], reader.ReadByte());
        }

        phone.Engine.Cache.Clear();
        Spoil(Cloud.PathOf(chat, chat.Messages.First(message => message.Name.EndsWith(".msd")).Id));
        Assert.Throws<SealBrokenException>(() => phone.Read(chat, item));
    }

    [Fact]
    public async Task The_cache_does_not_outgrow_its_limit_and_keeps_what_was_used_last()
    {
        var folder = Path.Combine(Home, "кеш");
        long limit = 10_000;
        var cache = new Cache(folder, () => limit);
        var names = Enumerable.Range(0, 12).Select(_ => DocName.Data(DocName.NewId(), 0)).ToList();
        for (var i = 0; i < names.Count; i++)
        {
            cache.Write(names[i], 0, new byte[1000]);
            foreach (var file in Directory.EnumerateFiles(folder, $"{names[i].Id}*", SearchOption.AllDirectories)) File.SetLastWriteTimeUtc(file, DateTime.UtcNow.AddHours(i - 50));
            if (i == 5) Assert.NotNull(cache.Read(names[0], 0));
        }
        Assert.InRange(cache.Size, 1, limit);
        Assert.NotNull(cache.Read(names[0], 0));
        Assert.Null(cache.Read(names[1], 0));
        Assert.NotNull(cache.Read(names[^1], 0));
        limit = 3000;
        cache.Trim();
        Assert.InRange(cache.Size, 1, 3000);
        Assert.Equal(cache.Size, new Cache(folder, () => limit).Size);
        await Task.CompletedTask;
    }

    [Fact]
    public async Task Closing_the_viewer_stops_waiting_for_the_network()
    {
        var (phone, chat, item) = await Viewer("Видео.mp4", 5_000_000);
        var reader = phone.Engine.Originals.Open(chat.ChatId, item);
        phone.Td.Override = request => request.Type() == "downloadFile" ? "" : null;
        var reading = Task.Run(() => reader.ReadByte());
        await Task.Delay(200);
        Assert.False(reading.IsCompleted);
        reader.Dispose();
        await Assert.ThrowsAnyAsync<Exception>(() => reading.WaitAsync(TimeSpan.FromSeconds(3)));
        Assert.Throws<ObjectDisposedException>(() => reader.ReadByte());
    }
}

/// <summary>Программа работает только с выбранными группами.</summary>
public sealed class ChoiceTests : LabTests
{
    [Fact]
    public async Task Only_closed_groups_are_offered()
    {
        Cloud.AddChat("Моя закрытая");
        Cloud.AddChat("Открытая").Address = "otkrytaya";
        Cloud.AddChat("Чужой канал", channel: true).Status = "chatMemberStatusMember";
        Cloud.AddChat("В архиве чатов").Archived = true;
        var device = await NewDevice();
        Assert.Equal(["В архиве чатов", "Моя закрытая"], (await device.Engine.Chats.List()).Select(chat => chat.Title));
        var created = await device.Engine.Chats.Create("Новый канал", channel: true);
        Assert.True(created is { IsChannel: true, Mine: true, IsOpen: false, CanSend: true });
    }

    [Fact]
    public async Task Other_chats_are_not_read()
    {
        var other = Cloud.AddChat("Личная переписка");
        var (device, chat) = await NewArchive();
        await Pack(device, chat, Source("Лиса.jpg"));
        await Sent(device);
        await Task.Delay(300);
        Assert.All(device.Td.RequestsOf("searchChatMessages"), request => Assert.Equal(chat.ChatId, request.Long("chat_id")));
        Assert.DoesNotContain(device.Td.RequestsOf("getChat"), request => request.Long("chat_id") == other.ChatId);
    }

    [Fact]
    public async Task Foreign_files_in_the_group_are_left_alone()
    {
        var (device, chat) = await NewArchive();
        Cloud.Accept(chat, Source("отпуск.jpg"));
        await Pack(device, chat, Source("Лиса.jpg"));
        await Sent(device);
        device.Engine.Look();
        await Until(() => device.Archive(chat).Files.Count == 2, "свои файлы учтены");
        Assert.Single(device.Archive(chat).Items);
        await device.Engine.Erase(chat.ChatId, device.Item(chat, "Лиса.jpg")!);
        Assert.Equal("отпуск.jpg", Assert.Single(chat.Messages).Name);
    }
}

/// <summary>Компьютер и телефон понимают друг друга. Образцы лежат в папке vectors, их пишут обе программы.</summary>
public sealed class PhoneAndComputerTests : LabTests
{
    private const string Password = "лиса и ёжик";

    private static void Copy(string from, string to)
    {
        Directory.CreateDirectory(to);
        foreach (var file in Directory.EnumerateFiles(from, "*", SearchOption.AllDirectories))
        {
            var target = Path.Combine(to, Path.GetRelativePath(from, file));
            Directory.CreateDirectory(Path.GetDirectoryName(target)!);
            File.Copy(file, target, overwrite: true);
        }
    }

    /// <summary>Записывает образец для телефона, только если попросили: WRITE_CLOUD=папка.</summary>
    [Fact]
    public async Task Writes_an_archive_for_the_phone()
    {
        if (Environment.GetEnvironmentVariable("WRITE_CLOUD") is not { Length: > 0 } folder) return;
        var chat = Cloud.AddChat("Мой архив");
        var device = await NewDevice(partSize: 1_100_000);
        device.Engine.Keys.Create(Device.Password);
        await device.Connect(chat);
        var foxes = device.Engine.AddCategory(chat.ChatId, "Лисы");
        await Pack(device, chat, Source("Лиса у реки.jpg", 60_000), foxes, "у моста, «в снегу»");
        await Pack(device, chat, Source("Длинное видео.mp4", 2_400_000));
        await Sent(device);
        Copy(Path.Combine(Home, "server"), folder);
        File.WriteAllText(Path.Combine(folder, "key.mskey"), device.Engine.Keys.Export(Password));
    }

    [Fact]
    public async Task Opens_what_the_phone_wrote()
    {
        var sample = Path.Combine(AppContext.BaseDirectory, "vectors", "cloud-android");
        var server = Path.Combine(Home, "server-android");
        Copy(sample, server);
        var cloud = new FakeCloud(server);
        var chat = cloud.Chats.Single(chat => chat.Title == "Мой архив");
        var device = await NewDevice(cloud: cloud);
        Assert.True(device.Engine.Keys.Import(File.ReadAllText(Path.Combine(sample, "key.mskey")), Password, Device.Password));
        await device.Connect(chat);
        // Телефон открыл архив с компьютера, исправил карточку, завёл категорию и добавил свой снимок.
        await Until(() => device.Archive(chat) is { Items.Count: 3, Categories.Count: 2 } && device.Item(chat, "Лиса у реки.jpg") is { Rev: 2 }, "каталог с телефона вместе с правкой");
        var fox = device.Item(chat, "Лиса у реки.jpg")!;
        Assert.Equal((2, "исправлено на телефоне", "Собаки"), (fox.Rev, fox.Comment, device.Archive(chat).Categories[fox.Category].Card.Name));
        Assert.Equal(PlainProbe.Thumb, await device.Engine.Synchronizer.ThumbOf(chat.ChatId, device.Archive(chat).Items[fox.Id].File, default));
        Assert.Equal(Content("Лиса у реки.jpg", 60_000), device.Read(chat, fox));
        Assert.Equal((3, ItemType.Video), (device.Item(chat, "Длинное видео.mp4")!.Parts, device.Item(chat, "Длинное видео.mp4")!.Type));
        Assert.Equal(Content("Длинное видео.mp4", 2_400_000), device.Read(chat, device.Item(chat, "Длинное видео.mp4")!));
        var photo = device.Item(chat, "Снимок с телефона.jpg")!;
        Assert.Equal((ItemType.Photo, 4000, 3000, "image/jpeg"), (photo.Type, photo.Width, photo.Height, photo.Mime));
        Assert.Equal(DateTimeOffset.Parse("2024-05-06T07:08:09.123+05:00"), photo.Created);
        Assert.Equal(Content("Снимок с телефона.jpg", 1_300_000), device.Read(chat, photo));
        // Повтор узнаётся, хотя первый файл добавил телефон.
        Assert.IsType<PackResult.Duplicate>(await device.Pack(chat, Source("Снимок с телефона.jpg", 1_300_000), new Draft("повтор")));
    }
}
