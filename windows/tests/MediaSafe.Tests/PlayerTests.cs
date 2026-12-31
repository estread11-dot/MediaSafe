using System.Windows.Threading;
using MediaSafe.Fakes;
using MediaSafe.Storage;
using MediaSafe.Ui;
using MediaSafe.Vault;
using MediaSafe.Work;

namespace MediaSafe.Tests;

/// <summary>Видео в ленте, просмотр и музыка: на настоящих записях, но без звука.</summary>
public sealed class PlayerTests : LabTests
{
    private static readonly string Media = Path.Combine(AppContext.BaseDirectory, "vectors", "media");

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

    private async Task<(Device Device, FakeChat Chat, ShellModel Shell)> Filled(params string[] names)
    {
        var (device, chat) = await NewArchive();
        device.Engine.Options.Update(options => options with { Volume = 0 });
        foreach (var name in names)
        {
            // Одинаковые записи архив не принял бы, поэтому в конец каждой дописан её номер.
            var path = Path.Combine(Home, name);
            File.WriteAllBytes(path, [.. File.ReadAllBytes(Path.Combine(Media, name.EndsWith(".mp3") ? "sound.mp3" : "video.mp4")), .. System.Text.Encoding.UTF8.GetBytes(name)]);
            await device.Pack(chat, path, new Draft(name));
        }
        await Sent(device);
        var shell = new ShellModel(device.Engine, new Themes(device.Engine.Options, () => false), asked.Add, (_, _) => { });
        await Until(() =>
        {
            shell.Refresh();
            return Items(shell).Count == names.Length && Items(shell).All(item => item.State == ItemState.Stored);
        }, "всё на экране");
        return (device, chat, shell);
    }

    private static List<ItemModel> Items(ShellModel shell) => [.. shell.Feed.Rows.OfType<MessageRow>().SelectMany(row => row.Items)];

    [Fact]
    public Task Visible_videos_play_in_the_feed_and_stop_when_they_are_gone() => OnScreen(async () =>
    {
        var (device, _, shell) = await Filled("1.mp4", "2.mp4", "3.mp4", "4.mp4");
        var videos = Items(shell);
        shell.Videos.Show(videos);
        // Одновременно играют не больше трёх, и все без звука.
        Assert.Equal([true, true, true, false], videos.Select(video => video.Mini is not null));
        await Until(() => shell.Videos.Playing.All(player => player.IsRunning), "видео пошли");
        Assert.All(shell.Videos.Playing, player => Assert.True(player.IsMuted && player.Player.IsMuted && player.Player.IsLooping));
        videos[1].Mini!.ToggleSoundCommand.Execute(null);
        videos[0].Mini!.ToggleSoundCommand.Execute(null);
        Assert.Equal([false, true, true], shell.Videos.Playing.Select(player => player.IsMuted));

        // Прокрутили: первые два закрылись, четвёртое завелось, третье играет дальше без запинки.
        var third = videos[2].Mini;
        shell.Videos.Show([videos[2], videos[3]]);
        Assert.Equal([false, false, true, true], videos.Select(video => video.Mini is not null));
        Assert.Same(third, videos[2].Mini);

        // Открыли просмотр: лента замерла, а видео продолжилось с того же места.
        await Until(() => videos[2].Mini!.Player.Position > TimeSpan.FromMilliseconds(400), "третье видео прошло немного");
        shell.OpenItemCommand.Execute(videos[2]);
        Assert.Empty(shell.Videos.Playing);
        var viewer = shell.Viewer!;
        await Until(() => viewer.Player!.IsMoving, "видео в просмотре идёт");
        Assert.InRange(viewer.Player!.Place, 0.3, 60);
        shell.CloseViewer();

        // В настройках выбрана одна картинка: само видео не трогаем.
        device.Engine.Options.Update(options => options with { FeedVideo = FeedVideo.Picture });
        shell.Videos.Show(videos);
        Assert.Empty(shell.Videos.Playing);
        device.Engine.Options.Update(options => options with { FeedVideo = FeedVideo.Small });
        shell.Videos.Show(videos);
        Assert.Equal(3, shell.Videos.Playing.Count);
        shell.Watch(false);
        Assert.Empty(shell.Videos.Playing);
        shell.Dispose();
    });

    [Fact]
    public Task The_next_video_is_ready_before_it_is_opened() => OnScreen(async () =>
    {
        var (device, _, shell) = await Filled("1.mp4", "2.mp4", "3.mp4");
        var videos = Items(shell);
        bool IsHere(int number) => device.Engine.Originals.IsHere(videos[number].Card);
        device.Engine.Cache.Clear();
        shell.OpenItemCommand.Execute(videos[0]);
        await Until(() => shell.Viewer!.Player!.IsMoving, "первое видео идёт");
        await Until(() => IsHere(0) && IsHere(1), "второе скачано заранее");
        Assert.False(IsHere(2));

        // Листают назад, и готовится то, что с той стороны.
        shell.CloseViewer();
        device.Engine.Cache.Clear();
        shell.OpenItemCommand.Execute(videos[2]);
        await Until(() => IsHere(1), "у последнего рядом только предыдущее");
        shell.Viewer!.PreviousCommand.Execute(null);
        await Until(() => IsHere(0), "и дальше в ту же сторону");

        // Выключено, и скачивается только то, что смотрят.
        shell.CloseViewer();
        device.Engine.Options.Update(options => options with { NextAhead = false });
        device.Engine.Cache.Clear();
        shell.OpenItemCommand.Execute(videos[0]);
        await Until(() => shell.Viewer!.Player!.IsMoving, "первое видео снова идёт");
        await Task.Delay(1500);
        Assert.False(IsHere(1));

        // Закрыли просмотр, и запас больше не нужен.
        shell.CloseViewer();
        device.Engine.Options.Update(options => options with { NextAhead = true });
        device.Engine.Cache.Clear();
        Cloud.DownloadTime = TimeSpan.FromMilliseconds(300);
        shell.OpenItemCommand.Execute(videos[0]);
        shell.CloseViewer();
        Cloud.DownloadTime = TimeSpan.Zero;
        await Task.Delay(1200);
        Assert.False(IsHere(1));
        shell.Dispose();
    });

    /// <summary>Загружают сразу много видео: каждое новое не должно заводить видеокарту ещё и в ленте.</summary>
    [Fact]
    public Task While_files_are_being_encrypted_new_videos_do_not_start_in_the_feed() => OnScreen(async () =>
    {
        var (device, chat, shell) = await Filled("1.mp4", "2.mp4");
        var videos = Items(shell);
        shell.Videos.Show([videos[0]]);
        var asked = 0;
        shell.PropertyChanged += (_, change) => asked += change.PropertyName == nameof(ShellModel.Videos) ? 1 : 0;

        // Диска не хватает, и шифрование ждёт, пока уйдёт зашифрованное раньше.
        var room = device.Engine.Packer.FreeSpace;
        device.Td.SetOnline(false);
        await device.Pack(chat, Source("Первый.bin", 5000), new Draft("Первый.bin"));
        device.Engine.Packer.FreeSpace = _ => 0;
        Assert.True(device.Engine.Importer.Add([new ImportJob(chat.ChatId, Source("Второй.bin", 5000), new Draft("Второй.bin"))]));
        shell.Videos.Show(videos);
        Assert.Equal([true, false], videos.Select(video => video.Mini is not null));
        shell.Refresh();
        Assert.Equal(0, asked);

        device.Engine.Packer.FreeSpace = room;
        await Until(() => !device.Engine.Importer.IsBusy, "всё зашифровано");
        shell.Refresh();
        shell.Refresh();
        Assert.Equal(1, asked);
        shell.Videos.Show(videos);
        Assert.Equal([true, true], videos.Select(video => video.Mini is not null));
        device.Td.SetOnline(true);
        shell.Dispose();
    });

    /// <summary>Картинки видео спрятали от посторонних: в ленте ничего не играет и не расшифровывается, а потом всё возвращается.</summary>
    [Fact]
    public Task Hidden_videos_show_nothing_until_they_are_opened() => OnScreen(async () =>
    {
        var (device, chat, shell) = await Filled("1.mp4", "2.mp4");
        var videos = Items(shell);
        shell.Videos.Show(videos);
        Assert.Equal(2, shell.Videos.Playing.Count);

        device.Engine.Options.Update(options => options with { HideVideos = true });
        shell.Refresh();
        await device.Pack(chat, Source("Лиса.jpg"), new Draft("Лиса.jpg"));
        shell.Refresh();
        var photo = Items(shell).Single(item => item.Name == "Лиса.jpg");
        Assert.Equal((true, true, false), (videos[0].IsVeiled, videos[1].IsVeiled, photo.IsVeiled));
        shell.Videos.Show(videos);
        Assert.Empty(shell.Videos.Playing);
        Assert.All(videos, video => Assert.Null(video.Picture));

        // Нажали на видео: его открыли нарочно, и оно играет.
        shell.OpenItemCommand.Execute(videos[0]);
        await Until(() => shell.Viewer!.Player!.IsMoving, "видео в просмотре идёт");
        shell.CloseViewer();

        device.Engine.Options.Update(options => options with { HideVideos = false });
        shell.Refresh();
        Assert.All(videos, video => Assert.False(video.IsVeiled));
        shell.Videos.Show(videos);
        Assert.Equal(2, shell.Videos.Playing.Count);
        shell.Dispose();
    });

    [Fact]
    public Task Heavy_videos_wait_for_a_click_unless_they_are_already_here() => OnScreen(async () =>
    {
        var (device, chat, shell) = await Filled("1.mp4");
        var video = Items(shell)[0];
        // Будто видео весит гигабайт: в карточке другой размер, а в кеше такого файла нет.
        device.Engine.Catalog.Change(chat.ChatId, archive => archive with { Items = archive.Items.SetItem(video.Id, archive.Items[video.Id] with { File = DocName.Card(DocName.NewId()).ToString(), Card = video.Card with { Size = 1L << 30, Parts = 1, Part = 2L << 30 } }) });
        shell.Refresh();
        Assert.Equal(1L << 30, video.Card.Size);
        shell.Videos.Show([video]);
        Assert.Empty(shell.Videos.Playing);
        shell.Dispose();
    });

    [Fact]
    public Task When_a_video_ends_it_stops_repeats_or_gives_way_to_the_next() => OnScreen(async () =>
    {
        var (device, _, shell) = await Filled("1.mp4", "2.mp4");
        shell.OpenItemCommand.Execute(Items(shell)[0]);
        var viewer = shell.Viewer!;
        await ToTheEnd(viewer);
        await Until(() => viewer.Player!.Player.State == MediaSafe.Media.PlaybackState.Ended, "видео остановилось в конце");
        Assert.Equal("1.mp4", viewer.Title);

        // По кругу: запись начинается снова.
        viewer.Player!.TurnRepeatCommand.Execute(null);
        Assert.Equal((Repeat.One, true), (device.Engine.Options.Current.VideoRepeat, viewer.Player.Player.IsLooping));
        viewer.Player.Toggle();
        await ToTheEnd(viewer);
        await Until(() => viewer.Player!.IsMoving && viewer.Player.Place < viewer.Player.Length - 1, "видео пошло по второму кругу");
        Assert.Equal("1.mp4", viewer.Title);

        // Подряд: после первого второе, а после второго снова первое.
        viewer.Player.TurnRepeatCommand.Execute(null);
        Assert.Equal(Repeat.All, device.Engine.Options.Current.VideoRepeat);
        await ToTheEnd(viewer);
        await Until(() => viewer.Title == "2.mp4", "включилось следующее");
        await ToTheEnd(viewer);
        await Until(() => viewer.Title == "1.mp4", "после последнего снова первое");
        viewer.NextCommand.Execute(null);
        Assert.Equal("2.mp4", viewer.Title);
        shell.Dispose();

        static async Task ToTheEnd(ViewerModel viewer)
        {
            await Until(() => viewer.Player is { Length: > 1, IsMoving: true }, "видео открылось");
            viewer.Player!.Place = viewer.Player.Length - 0.4;
        }
    });

    [Fact]
    public Task Songs_play_one_after_another_while_the_feed_is_scrolled() => OnScreen(async () =>
    {
        var (device, _, shell) = await Filled("Утро.mp3", "1.mp4", "Вечер.mp3", "Ночь.mp3");
        var items = Items(shell);
        shell.OpenItemCommand.Execute(items.Single(item => item.Name == "Вечер.mp3"));
        var music = shell.Music!;
        Assert.Null(shell.Viewer);
        Assert.Equal(("Вечер", true, true), (music.Item.Title, music.Item.IsCurrent, music.Item.IsPlaying));
        await Until(() => music.Player.IsMoving, "песня играет");
        Assert.False(music.Player.KeepsAwake);
        // Песня короткая. Пока проверяем паузу, пусть идёт по кругу.
        music.Player.Repeat = Repeat.One;

        // Нажатие на ту же песню ставит её на паузу и снова включает.
        shell.OpenItemCommand.Execute(music.Item);
        for (var i = 0; i < 300 && music.Item.IsPlaying; i++) await Task.Delay(10);
        Assert.True(!music.Item.IsPlaying, $"пауза: {music.Item.Title} {music.Player.Player.State} {music.Player.IsPlaying} {music.Player.Place:0.0} из {music.Player.Length:0.0} {music.Player.Error}");
        shell.OpenItemCommand.Execute(music.Item);
        await Until(() => music.Player.IsMoving, "снова играет");

        // Видео в просмотре заглушает музыку, а потом она продолжается.
        shell.OpenItemCommand.Execute(items.Single(item => item.Name == "1.mp4"));
        await Until(() => !music.Player.IsPlaying, "музыка молчит");
        shell.CloseViewer();
        await Until(() => music.Player.IsMoving, "музыка продолжилась");
        music.Player.Repeat = Repeat.Off;

        music.NextCommand.Execute(null);
        Assert.Equal("Ночь", music.Item.Title);
        Assert.Equal([false, false, false, true], items.Select(item => item.IsCurrent));
        // Последняя песня кончилась. Когда играют все по кругу, включается первая.
        music.Player.Repeat = Repeat.All;
        await ToTheEnd();
        await Until(() => music.Item.Title == "Утро", "по кругу");
        music.PreviousCommand.Execute(null);
        Assert.Equal("Ночь", music.Item.Title);
        music.Player.Repeat = Repeat.Off;
        await ToTheEnd();
        await Until(() => shell.Music is null, "доиграла и закрылась");
        Assert.DoesNotContain(items, item => item.IsCurrent || item.IsPlaying);
        shell.Dispose();

        async Task ToTheEnd()
        {
            await Until(() => music.Player is { Length: > 1, IsMoving: true }, "песня открылась");
            music.Player.Place = music.Player.Length - 0.4;
        }
    });
}
