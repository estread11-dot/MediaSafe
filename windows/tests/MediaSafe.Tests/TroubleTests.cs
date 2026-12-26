using System.Windows.Threading;
using MediaSafe.Crypto;
using MediaSafe.Fakes;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Ui;
using MediaSafe.Vault;
using MediaSafe.Work;

namespace MediaSafe.Tests;

/// <summary>Редкие беды: нет места или связи, архив заперли, программа исчезла посреди дела.</summary>
public sealed class ImportTroubleTests : LabTests
{
    private ImportJob Job(FakeChat chat, string name, int size = 200_000) => new(chat.ChatId, Source(name, size), new Draft(name));

    private static Task Done(Device device) => Until(() => !device.Engine.Importer.IsBusy, "все файлы обработаны");

    [Fact]
    public async Task What_was_not_added_is_told_even_after_the_lock_and_a_restart()
    {
        var (device, chat) = await NewArchive();
        var gone = Job(chat, "Пропажа.jpg");
        File.Delete(gone.Path);
        device.Engine.Importer.Add([Job(chat, "Лиса.jpg", 9_000_000), gone]);
        device.Engine.Lock();
        await Done(device);
        await Sent(device);
        Assert.Equal((1, "Пропажа.jpg"), (device.Engine.Importer.Report!.Added, Assert.Single(device.Engine.Importer.Report.Failed).Job.Draft.Name));

        // На диске имя есть, но прочитать его нельзя.
        var ledger = Path.Combine(device.Folder, "import.bin");
        Assert.DoesNotContain("Пропажа", File.ReadAllText(ledger));
        await device.Crash();
        await device.Start();
        Assert.True(device.Engine.Keys.Unlock(Device.Password));
        await Until(() => device.Engine.Importer.Report is not null, "после перезапуска об этом сказано снова");
        Assert.IsType<FileNotFoundException>(Assert.Single(device.Engine.Importer.Report!.Failed).Reason, exactMatch: false);
        device.Engine.Importer.ReportSeen();
        Assert.Null(device.Engine.Importer.Report);
        Assert.False(File.Exists(ledger));
    }

    [Fact]
    public async Task Chosen_files_survive_the_end_of_the_program()
    {
        var (device, chat) = await NewArchive();
        device.Engine.Importer.Add([.. Enumerable.Range(0, 6).Select(number => Job(chat, $"Видео {number}.mp4", 6_000_000))]);
        await Until(() => device.Engine.Importer.View is { Number: >= 2 }, "шифрование идёт");
        await device.Crash();
        await device.Start();
        Assert.True(device.Engine.Keys.Unlock(Device.Password));
        await Until(() => device.Archive(chat).Items.Count == 6 && !device.Engine.Importer.IsBusy, "добавились все шесть");
        await Sent(device);
        // Две части и карточка на каждое видео, и ничего дважды.
        Assert.Equal(18, chat.Messages.Count);
        Assert.Equal((0, 0), (device.Engine.Importer.Report!.Failed.Length, device.Engine.Importer.Report.Known.Length));
        Assert.Equal(Content("Видео 5.mp4", 6_000_000), device.Read(chat, device.Item(chat, "Видео 5.mp4")!));
    }

    [Fact]
    public async Task On_a_full_disk_files_wait_for_their_turn()
    {
        var (device, chat) = await NewArchive();
        var room = long.MaxValue;
        device.Engine.Packer.FreeSpace = _ => room;
        Cloud.Online = false;
        device.Td.SetOnline(false);
        await Pack(device, chat, Source("Лиса.jpg"));
        room = 1_000_000;
        device.Engine.Importer.Add([Job(chat, "Пёс.jpg"), Job(chat, "Кот.jpg")]);
        await Until(() => device.Engine.Importer.View is { IsWaiting: true, Number: 1 }, "файлы ждут места");
        Assert.Null(device.Engine.Importer.Report);
        room = long.MaxValue;
        Cloud.Online = true;
        device.Td.SetOnline(true);
        await Done(device);
        await Sent(device);
        Assert.Equal((2, 0), (device.Engine.Importer.Report!.Added, device.Engine.Importer.Report.Failed.Length));

        // Очередь пуста, ждать нечего: теперь об этом надо сказать.
        device.Engine.Importer.ReportSeen();
        room = 1_000_000;
        device.Engine.Importer.Add([Job(chat, "Ёж.jpg")]);
        await Done(device);
        Assert.IsType<NoRoomException>(Assert.Single(device.Engine.Importer.Report!.Failed).Reason);
    }

    [Fact]
    public async Task The_user_can_change_their_mind()
    {
        var (device, chat) = await NewArchive();
        device.Engine.Importer.Add([.. Enumerable.Range(0, 5).Select(number => Job(chat, $"Видео {number}.mp4", 9_000_000))]);
        await Until(() => device.Engine.Importer.View is { Number: 2 }, "шифруется второй файл");
        await device.Engine.Importer.Cancel();
        Assert.False(device.Engine.Importer.IsBusy);
        Assert.InRange(device.Archive(chat).Items.Count, 1, 2);
        Assert.False(File.Exists(Path.Combine(device.Folder, "import.bin")));
    }

    [Fact]
    public async Task Repeats_are_recognized_in_a_locked_archive_too()
    {
        var (device, chat) = await NewArchive();
        await Pack(device, chat, Source("Лиса.jpg"));
        await Sent(device);
        device.Engine.Importer.Add([Job(chat, "Видео.mp4", 9_000_000), Job(chat, "Лиса.jpg"), Job(chat, "Видео.mp4", 9_000_000)]);
        device.Engine.Lock();
        await Done(device);
        await Sent(device);
        Assert.Equal((1, 2, true), (device.Engine.Importer.Report!.Added, device.Engine.Importer.Report.Known.Length, device.Engine.Importer.Report.Known.All(known => known.Twin.IsSure)));
        device.Engine.Keys.Unlock(Device.Password);
        await Until(() => device.Archive(chat).Items.Count == 2, "материалов два");
    }

    [Fact]
    public async Task A_repeat_is_named_only_if_the_original_is_really_in_the_group()
    {
        var (device, chat) = await NewArchive();
        var fox = await Pack(device, chat, Source("Лиса.jpg"));
        await Sent(device);

        Cloud.Online = false;
        device.Td.SetOnline(false);
        await Until(() => !device.Engine.Account.Online.Value, "связи нет");
        Assert.Equal(new PackResult.Duplicate(new Twin(fox.Id, IsSure: false)), await device.Pack(chat, Source("Лиса.jpg"), new Draft("ещё раз")));
        Cloud.Online = true;
        device.Td.SetOnline(true);
        await Until(() => device.Engine.Account.Online.Value, "связь есть");
        Assert.Equal(new PackResult.Duplicate(new Twin(fox.Id, IsSure: true)), await device.Pack(chat, Source("Лиса.jpg"), new Draft("ещё раз")));

        // Сам файл стёрли из группы руками, а карточка осталась. Каталог об этом ещё не знает.
        Cloud.Delete(chat, chat.Messages.Single(message => message.Name == DocName.Data(fox.Id, 0).ToString()).Id);
        Assert.IsType<PackResult.Packed>(await device.Pack(chat, Source("Лиса.jpg"), new Draft("ещё раз")));
    }
}

/// <summary>Замок и каталог, когда всё происходит одновременно.</summary>
public sealed class LockTroubleTests : LabTests
{
    [Fact]
    public async Task The_archive_locks_even_when_the_disk_does_not_let_it_save()
    {
        var (device, chat) = await NewArchive();
        await Pack(device, chat, Source("Лиса.jpg"));
        await Sent(device);
        var told = 0;
        device.Engine.Keys.Changed += _ => throw new InvalidOperationException("чужая ошибка");
        device.Engine.Keys.Changed += _ => told++;
        using (new FileStream(Path.Combine(device.Folder, "catalog.bin.new"), FileMode.Create, FileAccess.Write, FileShare.None))
        {
            device.Engine.Lock();
            Assert.Equal((LockState.Locked, false, 0, 1), (device.Engine.Keys.State, device.Engine.Catalog.IsOpen, device.Engine.Catalog.All.Length, told));
        }
        Assert.True(device.Engine.Keys.Unlock(Device.Password));
        await Until(() => device.Item(chat, "Лиса.jpg") is not null, "материал снова виден");
    }

    [Fact]
    public async Task The_catalogue_is_never_sealed_with_an_erased_key()
    {
        var path = Path.Combine(Home, "catalog.bin");
        using var key = ArchiveKey.Create();
        var catalog = new Catalog(path);
        catalog.Open(key);
        catalog.Add(new Archive { ChatId = 1, Title = "0" });
        var stop = false;
        var saver = Task.Run(() =>
        {
            while (!Volatile.Read(ref stop)) catalog.Save();
        });
        for (var turn = 1; turn <= 400; turn++)
        {
            catalog.Change(1, archive => archive with { Title = turn.ToString() });
            catalog.Close();
            catalog.Open(key);
            Assert.Equal(turn.ToString(), Assert.Single(catalog.All).Title);
        }
        stop = true;
        await saver;
    }

    [Fact]
    public async Task Locking_in_the_middle_of_reading_leaves_no_holes()
    {
        var (first, chat) = await NewArchive();
        for (var number = 0; number < 230; number++) first.Engine.AddCategory(chat.ChatId, $"Категория {number}");
        await Until(() => first.Engine.Outbox.Items.IsEmpty, "всё отправлено", seconds: 40);

        var second = await NewDevice("телефон");
        Assert.True(second.Engine.Keys.Import(first.Engine.Keys.Export("п"), "п", Device.Password));
        var isLocked = false;
        second.Td.Override = request =>
        {
            if (isLocked || request.Type() != "searchChatMessages" || request.Long("from_message_id") == 0) return null;
            isLocked = true;
            second.Engine.Lock();
            Assert.True(second.Engine.Keys.Unlock(Device.Password));
            return null;
        };
        await second.Connect(chat);
        await Until(() => isLocked && second.Archive(chat) is { IsComplete: true, Categories.Count: 230 }, "прочитано всё до последней карточки", seconds: 40);
    }

    [Fact]
    public async Task The_groups_are_followed_even_if_settings_cannot_be_written()
    {
        var (first, chat) = await NewArchive();
        var second = await NewDevice("телефон");
        second.Engine.Keys.Import(first.Engine.Keys.Export("п"), "п", Device.Password);
        await using var blocked = new FileStream(Path.Combine(second.Folder, "settings.json.new"), FileMode.Create, FileAccess.Write, FileShare.None);
        await second.Connect(chat);
        await Until(() => second.Archive(chat).IsComplete, "группа просмотрена");
        await Pack(first, chat, Source("Лиса.jpg"));
        await Until(() => second.Item(chat, "Лиса.jpg") is not null, "новое по-прежнему появляется");
    }

    [Fact]
    public async Task What_was_deleted_elsewhere_while_locked_disappears_at_once()
    {
        var (first, chat) = await NewArchive();
        var fox = await Pack(first, chat, Source("Лиса.jpg"));
        await Pack(first, chat, Source("Пёс.jpg"));
        await Sent(first);
        var second = await NewDevice("телефон");
        second.Engine.Keys.Import(first.Engine.Keys.Export("п"), "п", Device.Password);
        await second.Connect(chat);
        await Until(() => second.Archive(chat).Items.Count == 2, "второе устройство видит оба");
        second.Engine.Lock();
        await first.Engine.Erase(chat.ChatId, fox);
        // Связь пропала, и спросить у самой группы уже не получится.
        Cloud.Online = false;
        second.Td.SetOnline(false);
        await Until(() => !second.Engine.Account.Online.Value, "связи нет");
        second.Engine.Keys.Unlock(Device.Password);
        Assert.Equal(["Пёс.jpg"], second.Archive(chat).Items.Values.Select(held => held.Card.Name));
        Cloud.Online = true;
    }
}

/// <summary>Удаление, просмотр и сами группы.</summary>
public sealed class GroupTroubleTests : LabTests
{
    [Fact]
    public async Task A_deleted_item_does_not_return_with_a_late_edit()
    {
        var (device, chat) = await NewArchive();
        var fox = await Pack(device, chat, Source("Лиса.jpg"));
        await Sent(device);
        Cloud.FateOf = _ => new Fate.StopAt(100);
        await device.Engine.Edit(chat.ChatId, fox.Id, card => card with { Comment = "у реки" });
        await device.Engine.Edit(chat.ChatId, fox.Id, card => card with { Comment = "у озера" });
        Assert.Equal(2, device.Engine.Outbox.Items.Length);
        Cloud.FateOf = _ => new Fate.Arrive();
        await device.Engine.Erase(chat.ChatId, fox);
        await Until(() => chat.Messages.Count == 0 && device.Engine.Outbox.Items.IsEmpty, "в группе ничего не осталось");
        await Task.Delay(300);
        Assert.Empty(chat.Messages);
        Assert.Empty(device.Archive(chat).Items);
    }

    [Fact]
    public async Task A_file_deleted_at_the_very_moment_of_sending_does_not_stay_in_the_group()
    {
        var (device, chat) = await NewArchive();
        var fox = await Pack(device, chat, Source("Лиса.jpg"));
        await Sent(device);
        var queue = Path.Combine(device.Folder, "queue");
        using var deleting = new ManualResetEventSlim();
        using var accepted = new ManualResetEventSlim();
        device.Td.Override = request =>
        {
            if (request.Type() == "deleteMessages" && !deleting.IsSet)
            {
                deleting.Set();
                accepted.Wait(TimeSpan.FromSeconds(10));
            }
            if (request.Type() != "sendMessage") return null;
            // Удаление уже началось. Сервер принимает правку, но ответить программе ещё не успел, а файл правки
            // тем временем стёрт вместе с материалом.
            deleting.Wait(TimeSpan.FromSeconds(10));
            var answer = device.Td.Handle(request);
            SpinWait.SpinUntil(() => chat.Messages.Count == 3, TimeSpan.FromSeconds(5));
            accepted.Set();
            SpinWait.SpinUntil(() => !Directory.EnumerateFileSystemEntries(queue).Any(), TimeSpan.FromSeconds(5));
            return answer;
        };
        await device.Engine.Edit(chat.ChatId, fox.Id, card => card with { Comment = "у реки" });
        await device.Engine.Erase(chat.ChatId, fox);
        await Until(() => chat.Messages.Count == 0, "в группе ничего не осталось");
    }

    [Fact]
    public async Task A_card_that_is_being_read_does_not_bring_a_deleted_item_back()
    {
        var (first, chat) = await NewArchive();
        var fox = await Pack(first, chat, Source("Лиса.jpg"));
        await Sent(first);
        var second = await NewDevice("телефон");
        second.Engine.Keys.Import(first.Engine.Keys.Export("п"), "п", Device.Password);
        await second.Connect(chat);
        await Until(() => second.Item(chat, "Лиса.jpg") is not null, "второе устройство видит лису");
        // Первое исправляет, а второе в эту секунду читает правку и удаляет материал.
        using var reading = new ManualResetEventSlim();
        using var erased = new ManualResetEventSlim();
        second.Td.Override = request =>
        {
            if (request.Type() != "readFilePart" || erased.IsSet) return null;
            var answer = second.Td.Handle(request);
            reading.Set();
            erased.Wait(TimeSpan.FromSeconds(10));
            return answer;
        };
        await first.Engine.Edit(chat.ChatId, fox.Id, card => card with { Comment = "у реки" });
        Assert.True(reading.Wait(TimeSpan.FromSeconds(10)));
        await second.Engine.Erase(chat.ChatId, fox);
        erased.Set();
        // Сама правка тоже исчезает: иначе на других устройствах от лисы осталась бы пустая карточка.
        await Until(() => chat.Messages.Count == 0, "в группе ничего не осталось");
        await Until(() => first.Archive(chat).Items.IsEmpty, "на первом устройстве тоже");
        Assert.Empty(second.Archive(chat).Items);
    }

    [Fact]
    public async Task An_edit_made_without_internet_does_not_revive_what_was_deleted_elsewhere()
    {
        var (first, chat) = await NewArchive();
        var fox = await Pack(first, chat, Source("Лиса.jpg"));
        await Sent(first);
        var second = await NewDevice("телефон");
        second.Engine.Keys.Import(first.Engine.Keys.Export("п"), "п", Device.Password);
        await second.Connect(chat);
        await Until(() => second.Item(chat, "Лиса.jpg") is not null, "второе устройство видит лису");
        // Правка второго стоит в очереди, а первое тем временем удаляет материал.
        Cloud.FateOf = _ => new Fate.StopAt(100);
        await second.Engine.Edit(chat.ChatId, fox.Id, card => card with { Comment = "у реки" });
        await first.Engine.Erase(chat.ChatId, fox);
        await Until(() => second.Engine.Outbox.Items.IsEmpty && second.Archive(chat).Items.IsEmpty, "правка отброшена вместе с материалом");
        await Task.Delay(300);
        Assert.Empty(chat.Messages);
    }

    [Fact]
    public async Task An_edit_that_arrives_in_the_middle_of_a_deletion_is_erased_too()
    {
        var (device, chat) = await NewArchive();
        var fox = await Pack(device, chat, Source("Лиса.jpg"));
        await Sent(device);
        Cloud.BytesPerSecond = 20_000;
        await device.Engine.Edit(chat.ChatId, fox.Id, card => card with { Comment = "у реки" });
        device.Td.Override = request =>
        {
            // Удаление уже началось, а правка как раз дошла.
            if (request.Type() == "deleteMessages") SpinWait.SpinUntil(() => device.Engine.Outbox.Items.IsEmpty, TimeSpan.FromSeconds(10));
            return null;
        };
        await device.Engine.Erase(chat.ChatId, fox);
        Assert.Empty(chat.Messages);
        Assert.Empty(device.Archive(chat).Files);
    }

    [Fact]
    public async Task Deleting_a_half_sent_video_leaves_nothing_in_the_group()
    {
        var (device, chat) = await NewArchive();
        Cloud.FateOf = name => name.EndsWith("-2.msd", StringComparison.Ordinal) ? new Fate.StopAt(1000) : new Fate.Arrive();
        var video = await Pack(device, chat, Source("Видео.mp4", 10_000_000));
        await Until(() => chat.Messages.Count == 2 && device.Engine.Uploader.View.Done > 6_000_000, "две части ушли, третья застряла");
        await device.Engine.Erase(chat.ChatId, video);
        Assert.Empty(chat.Messages);
        Assert.Empty(device.Archive(chat).Items);
        await Until(() => !Directory.EnumerateFileSystemEntries(Path.Combine(device.Folder, "queue")).Any(), "очередь пуста");
        // Застрявшая часть не должна занимать очередь: следующий материал уходит.
        await Pack(device, chat, Source("Лиса.jpg"));
        await Until(() => chat.Messages.Count == 2, "лиса ушла", seconds: 30);
        Assert.DoesNotContain(chat.Messages, message => message.Name.StartsWith(video.Id, StringComparison.Ordinal));
    }

    [Fact]
    public async Task Watching_and_saving_the_same_video_do_not_disturb_each_other()
    {
        var (device, chat) = await NewArchive();
        var video = await Pack(device, chat, Source("Видео.mp4", 6_000_000));
        await Sent(device);
        device.Engine.Cache.Clear();
        Cloud.DownloadTime = TimeSpan.FromMilliseconds(15);
        var saving = Task.Run(() => device.Read(chat, video));
        using (var viewer = device.Engine.Originals.Open(chat.ChatId, video))
        {
            var piece = new byte[1000];
            foreach (var place in new[] { 5_000_000, 100, 3_500_000, 2_000_000 })
            {
                viewer.Position = place;
                viewer.ReadExactly(piece);
                Assert.Equal(Content("Видео.mp4", 6_000_000)[place..(place + 1000)], piece);
            }
        }
        Assert.Equal(Content("Видео.mp4", 6_000_000), await saving);
    }

    [Fact]
    public async Task A_group_that_erases_itself_is_not_accepted()
    {
        var device = await NewDevice();
        device.Engine.Keys.Create(Device.Password);
        var fading = Cloud.AddChat("Исчезающая");
        fading.AutoDelete = 604_800;
        var picker = new PickerModel(device.Engine);
        await picker.Load();
        Assert.Contains("автоудаление через неделю", Assert.Single(picker.Rows).About);
        await picker.PickCommand.ExecuteAsync(picker.Rows[0]);
        Assert.Contains("Выключите в Telegram автоудаление", picker.Error);
        Assert.Empty(device.Engine.Catalog.All);

        // В новой группе, которую создаёт сама программа, автоудаления нет, даже если оно включено для всех новых.
        Cloud.AutoDeleteForNew = 86_400;
        picker.NewTitle = "Архив";
        await picker.CreateCommand.ExecuteAsync(null);
        var created = Cloud.Chats.Single(chat => chat.Title == "Архив");
        Assert.Equal((0, 0), (created.AutoDelete, device.Engine.TryPlace(created.ChatId, out var info) ? info!.AutoDelete : -1));

        // Его включили позже, с другого устройства.
        var status = new StatusModel(device.Engine, _ => { });
        var other = await NewDevice("телефон");
        await other.Engine.Chats.Find(created.ChatId);
        other.Td.Send(0, Td.Make("setChatMessageAutoDeleteTime", ("chat_id", created.ChatId), ("message_auto_delete_time", 86_400)).ToJsonString());
        await Until(() =>
        {
            status.Refresh(Cloud.Now);
            return status.IsTrouble;
        }, "программа предупреждает");
        Assert.Equal("Выключите в Telegram автоудаление в группе «Архив»: сообщения исчезнут через день.", status.Text);
    }
}

/// <summary>Архив запирается сам, что бы ни было на экране.</summary>
public sealed class IdleTests : LabTests
{
    [Fact]
    public async Task An_unfinished_first_run_locks_itself_too()
    {
        var device = await NewDevice();
        device.Engine.Keys.Create(Device.Password);
        device.Engine.Options.Update(options => options with { LockAfterMinutes = 1 });
        var done = new TaskCompletionSource<object?>();
        var screen = new Thread(() =>
        {
            var model = new AppModel(device.Engine, new Themes(device.Engine.Options, () => false), new FastTime(60));
            var first = model.Screen;
            var watch = new DispatcherTimer(TimeSpan.FromMilliseconds(50), DispatcherPriority.Background, (_, _) =>
            {
                if (model.Screen is not LockModel) return;
                done.TrySetResult(first);
                Dispatcher.ExitAllFrames();
            }, Dispatcher.CurrentDispatcher);
            watch.Start();
            Dispatcher.Run();
        }) { IsBackground = true };
        screen.SetApartmentState(ApartmentState.STA);
        screen.Start();
        Assert.IsType<SetupModel>(await done.Task.WaitAsync(TimeSpan.FromSeconds(15)));
        Assert.Equal(LockState.Locked, device.Engine.Keys.State);
    }
}
