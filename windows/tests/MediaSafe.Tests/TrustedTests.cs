using System.Windows.Threading;
using MediaSafe.Crypto;
using MediaSafe.Fakes;
using MediaSafe.Storage;
using MediaSafe.Ui;
using MediaSafe.Vault;
using MediaSafe.Work;

namespace MediaSafe.Tests;

/// <summary>Видео, которым доверяют: обычные файлы на диске, их очередь и уборка за ними.</summary>
public sealed class TrustedTests : LabTests
{
    private readonly List<DialogModel> asked = [];

    private static Task OnScreen(Func<Task> work)
    {
        var done = new TaskCompletionSource();
        var screen = new Thread(() =>
        {
            SynchronizationContext.SetSynchronizationContext(new DispatcherSynchronizationContext(Dispatcher.CurrentDispatcher));
            Dispatcher.CurrentDispatcher.BeginInvoke(async () =>
            {
                try
                {
                    await work();
                    done.SetResult();
                }
                catch (Exception e)
                {
                    done.SetException(e);
                }
                Dispatcher.CurrentDispatcher.BeginInvokeShutdown(DispatcherPriority.Background);
            });
            Dispatcher.Run();
        }) { IsBackground = true };
        screen.SetApartmentState(ApartmentState.STA);
        screen.Start();
        return done.Task;
    }

    private static string RootOf(Device device) => device.Engine.Trusted.Root;
    private static List<string> Opened(Device device) => !Directory.Exists(RootOf(device)) ? [] : [.. Directory.EnumerateFiles(RootOf(device), "*", SearchOption.AllDirectories).Select(file => Path.GetRelativePath(RootOf(device), file)).Order(StringComparer.Ordinal)];
    private static Task Ready(Device device, int count) => Until(() => device.Engine.Trusted.All.Count(video => video.IsReady) == count, $"открытых видео {count}");

    /// <summary>Два видео в «Лисах», одно без категории и снимок. В кеше ничего нет: всё пришлось бы скачивать.</summary>
    private async Task<(Device Device, FakeChat Chat, ItemCard Run, ItemCard Sleep, ItemCard Loose)> Filled(int size = 2_500_000)
    {
        var (device, chat) = await NewArchive();
        var foxes = device.Engine.AddCategory(chat.ChatId, "Лисы");
        var run = await Pack(device, chat, Source("Бежит.mp4", size), foxes);
        var sleep = await Pack(device, chat, Source("Спит.mp4", size), foxes);
        var loose = await Pack(device, chat, Source("Река.mp4", size));
        await Pack(device, chat, Source("Снимок.jpg"), foxes);
        await Sent(device);
        device.Engine.Cache.Clear();
        return (device, chat, run, sleep, loose);
    }

    [Fact]
    public async Task A_trusted_video_becomes_an_ordinary_file_and_goes_without_a_trace()
    {
        var (device, chat, run, _, loose) = await Filled();
        var trusted = device.Engine.Trusted;
        trusted.Trust(chat.ChatId, [run, loose]);
        Assert.Equal((2, 0), (trusted.All.Count, trusted.All.Count(video => video.IsReady && !File.Exists(video.Path))));
        await Ready(device, 2);
        // Внутри папки группы лежит папка категории, а файл побайтно тот же, с датой съёмки.
        Assert.Equal([@"Мой архив\Лисы\Бежит.mp4", @"Мой архив\Река.mp4"], Opened(device));
        var file = trusted.Find(run.Id)!.Path;
        Assert.Equal(Content("Бежит.mp4", 2_500_000), File.ReadAllBytes(file));
        Assert.Equal(run.Created.UtcDateTime, File.GetLastWriteTimeUtc(file), TimeSpan.FromSeconds(2));
        Assert.Equal((2, 5_000_000L), trusted.OnDisk);
        // Второй раз, зашифрованным, оно на диске не нужно.
        Assert.False(device.Engine.Originals.IsHere(run));
        Assert.Equal(0, device.Engine.Cache.Size / 1_000_000);

        // Плеер берёт открытый файл, а расшифровка ему больше не нужна.
        using (var play = device.Engine.Play(chat.ChatId, run)) Assert.IsType<FileStream>(play);
        // Стереть можно, даже пока оно играет.
        await using (var play = device.Engine.Play(chat.ChatId, run))
        {
            var mine = Path.Combine(Path.GetDirectoryName(file)!, "Моё.txt");
            File.WriteAllText(mine, "не трогать");
            Assert.Empty(await trusted.Forget(video => video.Id == run.Id));
            Assert.Null(trusted.Find(run.Id));
            // Чужой файл и папка под ним целы.
            Assert.Equal([@"Мой архив\Лисы\Моё.txt", @"Мой архив\Река.mp4"], Opened(device));
            File.Delete(mine);
        }
        using (var play = device.Engine.Play(chat.ChatId, run)) Assert.IsType<SealedReader>(play);

        // Последнее стёрлось вместе с опустевшими папками. Списка тоже больше нет.
        await trusted.Forget(_ => true);
        Assert.Equal((0, 0L), trusted.OnDisk);
        Assert.False(File.Exists(new AppPaths(device.Folder).Trusted));
        Directory.Delete(Path.Combine(RootOf(device), "Мой архив", "Лисы"));
        Assert.Empty(Directory.EnumerateFileSystemEntries(Path.Combine(RootOf(device), "Мой архив")));
        // В архиве всё осталось.
        Assert.Equal(Content("Бежит.mp4", 2_500_000), device.Read(chat, run));
    }

    [Fact]
    public async Task Empty_folders_go_away_and_twins_get_numbers()
    {
        var (device, chat, run, _, _) = await Filled(300_000);
        var twin = await Pack(device, chat, Source("Бежит.mp4", 400_000), run.Category);
        var odd = await Pack(device, chat, Source("CON.mp4", 300_100), run.Category);
        await Sent(device);
        device.Engine.Trusted.Trust(chat.ChatId, [run, twin, odd]);
        await Ready(device, 3);
        Assert.Equal([@"Мой архив\Лисы\_CON.mp4", @"Мой архив\Лисы\Бежит (2).mp4", @"Мой архив\Лисы\Бежит.mp4"], Opened(device));
        await device.Engine.Trusted.Forget(_ => true);
        Assert.False(Directory.Exists(RootOf(device)));
        Assert.True(Directory.Exists(Path.GetDirectoryName(RootOf(device))));
    }

    [Fact]
    public async Task The_queue_stops_with_the_lock_and_goes_on_from_the_same_place()
    {
        var (device, chat, run, sleep, _) = await Filled(20_000_000);
        var trusted = device.Engine.Trusted;
        Cloud.DownloadTime = TimeSpan.FromMilliseconds(40);
        trusted.Trust(chat.ChatId, [run, sleep]);
        await Until(() => trusted.View.Id == run.Id && trusted.View.Fraction > 0.5, "первое видео началось");
        Assert.Equal(2, trusted.View.Left);
        device.Engine.Lock();
        await Until(() => trusted.View.Id.Length == 0, "очередь встала");
        var part = trusted.Find(run.Id)!.Path + ".part";
        var started = new FileInfo(part).Length;
        Assert.True(started > 5_000_000, $"{started}");
        await Task.Delay(300);
        Assert.Equal(started, new FileInfo(part).Length);

        // Компьютер выключился внезапно, и в конце файла вместо данных нули: Windows не успела их записать.
        const int step = 8 << 20;
        using (var tail = new FileStream(part, FileMode.Open, FileAccess.Write))
        {
            tail.Position = (started - 1) / step * step;
            tail.Write(new byte[started - tail.Position]);
        }

        // Архив открыли, и очередь продолжает с последнего надёжного места, а не качает заново.
        var before = device.Td.Fetched;
        Cloud.DownloadTime = TimeSpan.Zero;
        Assert.True(device.Engine.Keys.Unlock(Device.Password));
        await Ready(device, 2);
        Assert.InRange(device.Td.Fetched - before, 0, 40_000_000 - started + step + 1_500_000);
        Assert.Equal(Content("Бежит.mp4", 20_000_000), File.ReadAllBytes(trusted.Find(run.Id)!.Path));
        Assert.Equal(Content("Спит.mp4", 20_000_000), File.ReadAllBytes(trusted.Find(sleep.Id)!.Path));
        Assert.DoesNotContain(Opened(device), file => file.EndsWith(".part"));
    }

    [Fact]
    public async Task Cancelling_the_queue_keeps_what_is_already_open()
    {
        var (device, chat, run, sleep, loose) = await Filled(20_000_000);
        var trusted = device.Engine.Trusted;
        trusted.Trust(chat.ChatId, [run]);
        await Ready(device, 1);
        Cloud.DownloadTime = TimeSpan.FromMilliseconds(60);
        trusted.Trust(chat.ChatId, [sleep, loose]);
        await Until(() => trusted.View.Id == sleep.Id && trusted.View.Fraction > 0.1, "второе видео началось");
        await trusted.CancelQueue();
        Assert.Equal([run.Id], trusted.All.Select(video => video.Id));
        Assert.Equal([@"Мой архив\Лисы\Бежит.mp4"], Opened(device));
        await Until(() => trusted.View == TrustView.Idle, "очередь пуста");
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task After_a_calm_exit_everything_stays_and_after_a_sudden_one_the_program_asks(bool isCalm)
    {
        var (device, chat, run, sleep, _) = await Filled(20_000_000);
        device.Engine.Trusted.Trust(chat.ChatId, [run]);
        await Ready(device, 1);
        Cloud.DownloadTime = TimeSpan.FromMilliseconds(60);
        device.Engine.Trusted.Trust(chat.ChatId, [sleep]);
        await Until(() => device.Engine.Trusted.View is { Fraction: > 0.1 } view && view.Id == sleep.Id, "второе видео началось");
        if (isCalm) device.Engine.Trusted.Leave();
        await device.Crash();
        Cloud.DownloadTime = TimeSpan.Zero;

        await device.Start();
        var trusted = device.Engine.Trusted;
        Assert.Equal((!isCalm, 2), (trusted.WasLeft, trusted.OnDisk.Count));
        Assert.True(device.Engine.Keys.Unlock(Device.Password));
        if (!isCalm)
        {
            // Пока на вопрос не ответили, очередь ждёт, а готовое играет.
            await Task.Delay(400);
            Assert.False(trusted.Find(sleep.Id)!.IsReady);
            using (var play = device.Engine.Play(chat.ChatId, run)) Assert.IsType<FileStream>(play);
            trusted.Resume();
        }
        await Ready(device, 2);

        // И если после этого программа снова исчезнет внезапно, она спросит.
        await device.Crash();
        await device.Start();
        Assert.True(device.Engine.Trusted.WasLeft);
        // Стереть можно и при запертом архиве.
        Assert.Equal(LockState.Locked, device.Engine.Keys.State);
        await device.Engine.Trusted.Forget(_ => true);
        Assert.False(Directory.Exists(RootOf(device)));
    }

    [Fact]
    public async Task Only_what_the_user_deletes_himself_disappears_from_the_disk()
    {
        var (device, chat, run, sleep, loose) = await Filled(300_000);
        var trusted = device.Engine.Trusted;
        trusted.Trust(chat.ChatId, [run, sleep, loose]);
        await Ready(device, 3);

        // Удалили из архива здесь: открытый файл тоже не нужен.
        await device.Engine.Erase(chat.ChatId, run);
        Assert.Equal([@"Мой архив\Лисы\Спит.mp4", @"Мой архив\Река.mp4"], Opened(device));

        // А если файл пропал из Telegram мимо программы, открытая копия может быть последней. Она остаётся.
        device.Td.DeleteByHand(chat, [.. device.Archive(chat).Files.Values]);
        await Until(() => device.Archive(chat).Items.Count == 0, "материалы пропали из каталога");
        await Task.Delay(200);
        Assert.Equal(2, Opened(device).Count);

        // Стёрли в Проводнике, и программа это заметила.
        File.Delete(trusted.Find(sleep.Id)!.Path);
        trusted.Look();
        Assert.Null(trusted.Find(sleep.Id));
        Assert.Equal((1, 300_000L), trusted.OnDisk);
    }

    [Fact]
    public async Task A_replaced_file_is_not_played_and_a_busy_one_is_reported()
    {
        var (device, chat, run, sleep, _) = await Filled(300_000);
        var trusted = device.Engine.Trusted;
        trusted.Trust(chat.ChatId, [run, sleep]);
        await Ready(device, 2);
        var mine = trusted.Find(run.Id)!.Path;
        File.WriteAllText(mine, "совсем другое");
        using (var play = device.Engine.Play(chat.ChatId, run)) Assert.IsType<SealedReader>(play);

        var busy = trusted.Find(sleep.Id)!.Path;
        using (new FileStream(busy, FileMode.Open, FileAccess.Read, FileShare.None))
        {
            Assert.Equal([(mine, Erasing.Changed), (busy, Erasing.Busy)], await trusted.Forget(_ => true));
            // О занятом программа помнит, хотя доверять ему уже перестали.
            Assert.Equal([sleep.Id], trusted.All.Select(video => video.Id));
            Assert.Equal((null, 1), (trusted.Find(sleep.Id), trusted.OnDisk.Count));
            using var play = device.Engine.Play(chat.ChatId, sleep);
            Assert.IsType<SealedReader>(play);
        }
        // Файл отпустили, и программа стёрла его сама. А то, что пользователь изменил, цело.
        await Until(() => trusted.All.Count == 0, "занятый файл стёрся");
        Assert.Equal([@"Мой архив\Лисы\Бежит.mp4"], Opened(device));
        Assert.Equal("совсем другое", File.ReadAllText(mine));
    }

    [Fact]
    public async Task A_busy_unfinished_file_is_not_forgotten()
    {
        var (device, chat, run, _, _) = await Filled(20_000_000);
        Cloud.DownloadTime = TimeSpan.FromMilliseconds(40);
        device.Engine.Trusted.Trust(chat.ChatId, [run]);
        await Until(() => device.Engine.Trusted.View.Fraction > 0.1, "видео началось");
        device.Engine.Lock();
        await Until(() => device.Engine.Trusted.View.Id.Length == 0, "очередь встала");
        var part = device.Engine.Trusted.Find(run.Id)!.Path + ".part";
        using (new FileStream(part, FileMode.Open, FileAccess.Read, FileShare.None))
        {
            await device.Engine.Trusted.CancelQueue();
            Assert.Equal((null, 1), (device.Engine.Trusted.Find(run.Id), device.Engine.Trusted.OnDisk.Count));
            // Программа внезапно исчезла, но и в следующий раз помнит, что обрывок надо стереть. Спрашивать об этом незачем.
            await device.Crash();
            await device.Start();
            Assert.False(device.Engine.Trusted.WasLeft);
        }
        await Until(() => device.Engine.Trusted.All.Count == 0, "обрывок стёрся сам");
        Assert.False(File.Exists(part));
    }

    [Fact]
    public async Task A_video_finished_at_the_moment_of_refusal_goes_too()
    {
        var (device, chat, run, _, _) = await Filled(300_000);
        var trusted = device.Engine.Trusted;
        for (var attempt = 0; attempt < 30; attempt++)
        {
            await Until(() => trusted.View == TrustView.Idle, "очередь пуста");
            trusted.Trust(chat.ChatId, [run]);
            // Отказ приходится то на последний кусок, то на сброс на диск, то на только что готовый файл.
            SpinWait.SpinUntil(() => trusted.View.Fraction >= 1 || trusted.Find(run.Id) is { IsReady: true }, 5000);
            if (attempt % 3 > 0) Thread.Sleep(attempt % 3);
            Assert.Empty(await trusted.Forget(_ => true));
            Assert.Equal((0, 0), (trusted.All.Count, Opened(device).Count));
        }
    }

    /// <summary>Меняет в списке метку диска: как будто файлы записаны на другой, которого сейчас нет.</summary>
    private static void Relabel(Device device, string from, string to)
    {
        var path = new AppPaths(device.Folder).Trusted;
        var text = System.Text.Encoding.UTF8.GetString([.. File.ReadAllBytes(path).Reverse()]);
        Assert.Contains(from, text);
        File.WriteAllBytes(path, [.. System.Text.Encoding.UTF8.GetBytes(text.Replace(from, to)).Reverse()]);
    }

    [Fact]
    public async Task Videos_on_an_unplugged_disk_are_remembered()
    {
        var (device, chat, run, sleep, _) = await Filled(300_000);
        device.Engine.Trusted.Trust(chat.ChatId, [run, sleep]);
        await Ready(device, 2);
        var (disk, first) = (device.Engine.Trusted.Find(run.Id)!.Disk, device.Engine.Trusted.Find(run.Id)!.Path);
        Assert.Matches("^[0-9a-f]{8}$", disk);
        await device.Crash();
        Relabel(device, disk, "0000beef");

        // Диска нет, и спрашивать не о чем. Но забыть о файлах на нём нельзя.
        await device.Start();
        var trusted = device.Engine.Trusted;
        trusted.Look();
        Assert.Equal((false, 0, 2), (trusted.WasLeft, trusted.OnDisk.Count, trusted.All.Count));
        Assert.True(device.Engine.Keys.Unlock(Device.Password));
        await Until(() => device.Engine.Catalog.Find(chat.ChatId)?.Items.Count > 0, "каталог открыт");
        Assert.IsType<NoteModel>(TrustBoxes.Erase(device.Engine, _ => true));
        var stuck = await trusted.Forget(video => video.Id == run.Id);
        Assert.Equal([(first, Erasing.Away)], stuck);
        Assert.Contains("Когда вы его подключите", TrustBoxes.Explain(stuck, ""));
        Assert.Equal((null, 2), (trusted.Find(run.Id), Opened(device).Count));

        // Диск вернулся: ненужное стёрлось само, а о втором программа спросит.
        await device.Crash();
        Relabel(device, "0000beef", disk);
        await device.Start();
        await Until(() => !File.Exists(first), "видео стёрлось");
        Assert.Equal((true, 1), (device.Engine.Trusted.WasLeft, device.Engine.Trusted.OnDisk.Count));
    }

    [Fact]
    public async Task A_finished_file_without_a_mark_is_recognised()
    {
        var (device, chat, run, _, _) = await Filled(300_000);
        device.Engine.Trusted.Trust(chat.ChatId, [run]);
        await Ready(device, 1);
        await device.Crash();
        // Программа исчезла между последним байтом и отметкой: в списке видео ещё не готово, а файл уже лежит.
        Relabel(device, "\"IsReady\":true", "\"IsReady\":false");
        await device.Start();
        Assert.Equal((true, 1, true), (device.Engine.Trusted.WasLeft, device.Engine.Trusted.OnDisk.Count, device.Engine.Trusted.Find(run.Id)!.IsReady));
        Assert.Empty(await device.Engine.Trusted.Forget(_ => true));
        Assert.Empty(Opened(device));
    }

    [Fact]
    public Task A_piece_on_an_unplugged_disk_does_not_hold_the_exit() => OnScreen(async () =>
    {
        var (device, chat, run, _, loose) = await Filled(20_000_000);
        Cloud.DownloadTime = TimeSpan.FromMilliseconds(40);
        device.Engine.Trusted.Trust(chat.ChatId, [run]);
        await Until(() => device.Engine.Trusted.View.Fraction > 0.1, "видео началось");
        var (disk, part) = (device.Engine.Trusted.Find(run.Id)!.Disk, device.Engine.Trusted.Find(run.Id)!.Path + ".part");
        device.Engine.Trusted.Leave();
        await device.Crash();
        // Начатое осталось на другом диске, а на его месте теперь этот.
        Relabel(device, disk, "0000beef");
        Cloud.DownloadTime = TimeSpan.Zero;
        await device.Start();
        var trusted = device.Engine.Trusted;
        Assert.True(device.Engine.Keys.Unlock(Device.Password));
        await Until(() => trusted.View.Trouble is DiskAwayException, "видео ждёт свой диск");
        trusted.Trust(chat.ChatId, [loose]);
        await Until(() => trusted.Find(loose.Id) is { IsReady: true }, "второе видео открыто");

        var (left, model) = (0, new AppModel(device.Engine, new Themes(device.Engine.Options, () => false), TimeProvider.System));
        model.AskToLeave(() => left++);
        var question = Assert.IsType<QuestionModel>(model.Dialog);
        await question.AgreeCommand.ExecuteAsync(null);
        Assert.Equal((1, "", 0), (left, question.Error, trusted.OnDisk.Count));
        // Кусок на том диске не забыт: программа сотрёт его, когда диск вернётся.
        Assert.Equal((1, true), (trusted.All.Count(video => video.IsDoomed), File.Exists(part)));
    });

    [Fact]
    public async Task A_hopeless_video_does_not_hold_the_others()
    {
        var (device, chat, run, sleep, loose) = await Filled(300_000);
        var trusted = device.Engine.Trusted;
        var missing = Enumerable.Range('D', 23).Select(letter => (char)letter + @":\").First(root => !Directory.Exists(root));
        device.Engine.Options.Update(options => options with { TrustedRoot = Path.Combine(missing, AppPaths.OpenedName) });
        trusted.Trust(chat.ChatId, [run]);
        await Until(() => trusted.View.Trouble is not null, "диска с такой буквой нет");
        device.Engine.Options.Update(options => options with { TrustedRoot = "" });
        trusted.Trust(chat.ChatId, [sleep, loose]);
        await Ready(device, 2);
        await Until(() => trusted.View is { Trouble: not null, Left: 1 }, "первое ждёт свой диск");
        Assert.Equal("Диск, на который оно записывалось, не подключён.", Messages.Of(trusted.View.Trouble!));
    }

    [Fact]
    public async Task The_uninstaller_counts_and_erases_without_the_password()
    {
        var (device, chat, run, sleep, _) = await Filled(300_000);
        device.Engine.Trusted.Trust(chat.ChatId, [run, sleep]);
        await Ready(device, 2);
        var (list, root, busy) = (new AppPaths(device.Folder).Trusted, RootOf(device), device.Engine.Trusted.Find(run.Id)!.Path);
        await device.Crash();
        int Left(bool erase) => Trusted.CountLeft(list, new ReversingCipher(), erase);
        Assert.Equal(2, Left(erase: false));
        using (new FileStream(busy, FileMode.Open, FileAccess.Read, FileShare.None)) Assert.Equal(1, Left(erase: true));
        Assert.Equal((1, 0, 0), (Left(erase: false), Left(erase: true), Left(erase: false)));
        Assert.False(Directory.Exists(root));
        File.Delete(list);
        Assert.Equal(0, Left(erase: false));
    }

    [Fact]
    public async Task Without_room_the_queue_waits_for_it()
    {
        var (device, chat, run, _, _) = await Filled(300_000);
        var trusted = device.Engine.Trusted;
        trusted.Room = 1000;
        Assert.True(trusted.Lacking([run]) > 300_000);
        trusted.Trust(chat.ChatId, [run]);
        await Until(() => trusted.View.Trouble is IOException, "места нет");
        Assert.Equal("На диске закончилось место.", Messages.Of(trusted.View.Trouble!));
        Assert.Empty(Opened(device));
        trusted.Room = null;
        trusted.Retry();
        await Ready(device, 1);
    }

    [Fact]
    public Task The_window_explains_once_counts_and_cleans_up() => OnScreen(async () =>
    {
        var (device, chat, run, _, _) = await Filled(300_000);
        var engine = device.Engine;
        var told = new List<string>();
        var shell = new ShellModel(engine, new Themes(engine.Options, () => false), asked.Add, (text, _) => told.Add(text));
        ItemModel Item(string name) => shell.Feed.Rows.OfType<MessageRow>().SelectMany(row => row.Items).Single(item => item.Name == name);
        Assert.Equal((false, true), (Item("Снимок.jpg").CanTrust, Item("Бежит.mp4").CanTrust));

        // В первый раз сказано, что файл увидят все. Дальше без вопросов.
        shell.Trust(Item("Бежит.mp4"));
        var question = Assert.IsType<QuestionModel>(asked[^1]);
        Assert.Contains("увидит любой", question.Text);
        Assert.Contains(RootOf(device), question.Text);
        Assert.Empty(engine.Trusted.All);
        await question.AgreeCommand.ExecuteAsync(null);
        await Ready(device, 1);
        shell.Trust(Item("Река.mp4"));
        Assert.Single(asked);
        await Ready(device, 2);
        shell.Refresh();
        Assert.Equal((Trust.Open, Trust.Open, Trust.None), (Item("Бежит.mp4").Trust, Item("Река.mp4").Trust, Item("Спит.mp4").Trust));
        var (group, foxes, loose) = (shell.Places[0], shell.Places.OfType<CategoryRow>().First(), shell.Places.OfType<CategoryRow>().Last());
        Assert.Equal([(2, true), (1, true), (1, false)], new[] { group, foxes, loose }.Select(row => (row.Opened, row.CanTrust)));

        // Про целую группу спрашивает всегда: сколько их и сколько места.
        shell.TrustAllCommand.Execute(group);
        question = Assert.IsType<QuestionModel>(asked[^1]);
        Assert.StartsWith("1 видео, вместе 293 КБ. На диске ", question.Text);
        await question.AgreeCommand.ExecuteAsync(null);
        await Ready(device, 3);
        shell.Refresh();
        Assert.Equal((3, false), (group.Opened, group.CanTrust));

        await shell.Distrust(Item("Река.mp4"));
        Assert.Equal((Trust.None, "Открытый файл удалён. В архиве видео осталось."), (Item("Река.mp4").Trust, told[^1]));
        // «Удалить открытые видео» в категории чужих не трогает.
        shell.Trust(Item("Река.mp4"));
        await Ready(device, 3);
        shell.EraseOpenedCommand.Execute(foxes);
        question = Assert.IsType<QuestionModel>(asked[^1]);
        Assert.StartsWith("2 видео, ", question.Text);
        await question.AgreeCommand.ExecuteAsync(null);
        Assert.Equal([@"Мой архив\Река.mp4"], Opened(device));

        // Места не хватает: видно сколько нужно, и ничего не начато.
        engine.Trusted.Room = 1000;
        shell.TrustAllCommand.Execute(foxes);
        Assert.Contains("свободно", Assert.IsType<NoteModel>(asked[^1]).Text);
        engine.Trusted.Room = null;
        Assert.Single(engine.Trusted.All);
        shell.Dispose();
    });

    [Fact]
    public Task Closing_the_program_offers_to_delete_open_videos() => OnScreen(async () =>
    {
        var (device, chat, run, sleep, _) = await Filled(300_000);
        var engine = device.Engine;
        var model = new AppModel(engine, new Themes(engine.Options, () => false), TimeProvider.System);
        var left = 0;
        // Открытого нет, и спрашивать не о чем.
        model.AskToLeave(() => left++);
        Assert.Equal((1, null), (left, model.Dialog));

        engine.Trusted.Trust(chat.ChatId, [run, sleep]);
        await Ready(device, 2);
        // Архив заперт, но вопрос тот же.
        engine.Lock();
        await Until(() => model.Screen is LockModel, "замок");
        model.AskToLeave(() => left++);
        var question = Assert.IsType<QuestionModel>(model.Dialog);
        Assert.Equal(("Удалить открытые видео?", "Удалить и закрыть", "Оставить"), (question.Title, question.Accept, question.Other));
        Assert.Contains("2 видео", question.Text);
        // Крестик нажали дважды: второй вопрос не появляется.
        model.AskToLeave(() => left++);
        Assert.Same(question, model.Dialog);
        question.Close();
        Assert.Equal((1, null, 2), (left, model.Dialog, Opened(device).Count));

        // Файл занят: программа не закрывается и говорит почему.
        model.AskToLeave(() => left++);
        question = (QuestionModel)model.Dialog!;
        using (new FileStream(engine.Trusted.Find(run.Id)!.Path, FileMode.Open, FileAccess.Read, FileShare.None))
        {
            await question.AgreeCommand.ExecuteAsync(null);
            Assert.Contains("«Бежит.mp4» открыт в другой программе", question.Error);
            Assert.Equal(1, left);
        }
        await question.AgreeCommand.ExecuteAsync(null);
        Assert.Equal((2, 0), (left, Opened(device).Count));

        // Видео обрезали в другой программе. Стирать чужую работу нельзя, и программа об этом говорит.
        Assert.True(engine.Keys.Unlock(Device.Password));
        await Until(() => engine.Catalog.Find(chat.ChatId) is not null, "каталог открыт");
        engine.Trusted.Trust(chat.ChatId, [run]);
        await Ready(device, 1);
        File.WriteAllBytes(engine.Trusted.Find(run.Id)!.Path, new byte[1000]);
        model.AskToLeave(() => left++);
        question = (QuestionModel)model.Dialog!;
        await question.AgreeCommand.ExecuteAsync(null);
        Assert.Contains("Файл «Бежит.mp4» изменён другой программой", question.Error);
        Assert.Equal((2, 1), (left, Opened(device).Count));
        await question.AgreeCommand.ExecuteAsync(null);
        Assert.Equal((3, 1), (left, Opened(device).Count));
    });

    [Fact]
    public Task After_a_sudden_end_the_question_comes_before_the_password() => OnScreen(async () =>
    {
        var (device, chat, run, _, _) = await Filled(300_000);
        device.Engine.Trusted.Trust(chat.ChatId, [run]);
        await Ready(device, 1);
        await device.Crash();
        await device.Start();
        var model = new AppModel(device.Engine, new Themes(device.Engine.Options, () => false), TimeProvider.System);
        Assert.IsType<LockModel>(model.Screen);
        var question = Assert.IsType<QuestionModel>(model.Dialog);
        Assert.Contains("раньше, чем успела спросить", question.Text);
        await question.DecideCommand.ExecuteAsync(null);
        Assert.Equal((null, false, 1), (model.Dialog, device.Engine.Trusted.WasLeft, Opened(device).Count));
        // Оставили, но это не навсегда: при закрытии спросит снова.
        model.AskToLeave(() => { });
        Assert.IsType<QuestionModel>(model.Dialog);
    });

    [Fact]
    public Task The_place_for_open_videos_is_chosen_with_care() => OnScreen(async () =>
    {
        var (device, chat, run, _, _) = await Filled(300_000);
        var engine = device.Engine;
        var options = new OptionsModel(engine, new Themes(engine.Options, () => false), asked.Add, _ => new Emblem(System.Windows.Media.Brushes.Gray));
        Assert.Equal((RootOf(device), "Сейчас там ничего нет."), (options.TrustedRoot, options.TrustedUsed));
        options.TakeTrustedRoot(@"C:\Windows");
        Assert.Contains("папка Windows", options.TrustedError);
        // Папка рядом с тестами: во временную папку Windows программа ничего класть не согласится.
        var disk = Directory.CreateDirectory(Path.Combine(AppContext.BaseDirectory, "диск-" + Guid.NewGuid().ToString("n")[..8])).FullName;
        if (Files.Places.Refusal(disk) is not null) return;
        engine.Options.Update(known => known with { Folders = new FolderOptions { Root = Path.Combine(disk, "МедиаСейф"), IsPaused = true } });
        options.TakeTrustedRoot(Path.Combine(disk, "МедиаСейф", "внутри"));
        Assert.Contains("снова бы зашифровались", options.TrustedError);
        options.TakeTrustedRoot(disk);
        Assert.Equal(("", Path.Combine(disk, AppPaths.OpenedName)), (options.TrustedError, engine.Trusted.Root));

        engine.Trusted.Trust(chat.ChatId, [run]);
        await Ready(device, 1);
        options.Refresh();
        Assert.Equal((true, "Сейчас там 1 видео, 293 КБ."), (options.HasTrusted, options.TrustedUsed));
        // И наоборот: папку архива внутри открытых видео завести нельзя.
        var folders = new FoldersModel(engine, asked.Add);
        folders.Take(engine.Trusted.Root);
        Assert.Contains("открытые видео", folders.Error);
        options.EraseTrustedCommand.Execute(null);
        await Assert.IsType<QuestionModel>(asked[^1]).AgreeCommand.ExecuteAsync(null);
        Assert.False(Directory.Exists(engine.Trusted.Root));
        engine.Options.Update(known => known with { Folders = null });
        await Task.Delay(300);
        Directory.Delete(disk, recursive: true);
    });
}
