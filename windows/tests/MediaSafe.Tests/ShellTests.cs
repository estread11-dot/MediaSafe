using System.Windows.Threading;
using MediaSafe.Crypto;
using MediaSafe.Fakes;
using MediaSafe.Files;
using MediaSafe.Storage;
using MediaSafe.Ui;
using MediaSafe.Vault;
using MediaSafe.Work;

namespace MediaSafe.Tests;

/// <summary>Окно без самого окна: что в списках, на плитках и в окошках.</summary>
public sealed class ShellTests : LabTests
{
    private readonly List<DialogModel> asked = [];
    private readonly List<string> told = [];

    /// <summary>Модели окна живут в одном потоке, как и в настоящей программе.</summary>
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

    private ShellModel Open(Device device) => new(device.Engine, new Themes(device.Engine.Options, () => false), asked.Add, (text, _) => told.Add(text));

    private static Task See(ShellModel shell, Func<bool> ready, string what) => Until(() =>
    {
        shell.Refresh();
        return ready();
    }, what);

    /// <summary>То, что посередине окна: лента или найденное. Здесь от новых снимков к старым, хотя в ленте новое внизу.</summary>
    private static List<ItemModel> Items(ShellModel shell) => shell.IsFeed
        ? [.. shell.Feed.Rows.OfType<MessageRow>().SelectMany(row => row.Items).OrderByDescending(item => item.Card.Created)]
        : [.. shell.Rows.OfType<ItemModel>()];

    private static string Names(ShellModel shell) => string.Join(", ", Items(shell).Select(item => item.Name));

    /// <summary>То, что в галерее справа: месяцы в скобках, ряды плиток через плюс.</summary>
    private static string Shelf(ShellModel shell) => string.Join(" ", shell.Gallery.Rows.Select(row => row switch
    {
        HeadingRow month => $"[{month.Text}]",
        TileRow line => string.Join("+", line.Items.Select(item => item.Name)),
        _ => ((ItemModel)row).Name,
    }));

    private static CategoryRow Category(ShellModel shell, string name) => shell.Places.OfType<CategoryRow>().Single(row => row.Title == name);

    private T Asked<T>() where T : DialogModel => Assert.IsType<T>(asked[^1]);

    /// <summary>Три категории и пять материалов с разными датами и размерами.</summary>
    private async Task<(Device Device, FakeChat Chat, ShellModel Shell)> Filled()
    {
        var (device, chat) = await NewArchive();
        var shell = Open(device);
        var foxes = device.Engine.AddCategory(chat.ChatId, "Лисы");
        var dogs = device.Engine.AddCategory(chat.ChatId, "Собаки");
        foreach (var (name, category, comment, day, size) in new[]
        {
            ("Лиса 10.jpg", foxes, "у реки", "2026-12-25", 5000), ("Лиса 9.jpg", foxes, "", "2026-12-20", 7000), ("Прыжок.mp4", foxes, "Лисёнок прыгает", "2026-11-03", 90_000),
            ("Пёс.jpg", dogs, "", "2025-05-06", 6000), ("Записка.txt", "", "", "2024-01-02", 300),
        })
            await device.Pack(chat, Source(name, size), new Draft(name, category, comment, DateTimeOffset.Parse(day + "T12:00:00+03:00")));
        await Sent(device);
        await See(shell, () => Items(shell).Count == 5, "пять материалов на экране");
        return (device, chat, shell);
    }

    [Fact]
    public Task Groups_and_categories_look_like_chats_and_each_shows_its_own() => OnScreen(async () =>
    {
        var (_, _, shell) = await Filled();
        Assert.Equal(["Мой архив", "Лисы", "Собаки", "Без категории"], shell.Places.Select(row => row.Title));
        Assert.Equal(["5", "3", "1", "1"], shell.Places.Select(row => row.Count));
        Assert.All(shell.Places, row => Assert.Equal("", row.Badge));
        // Видно последнее сообщение: у видео его подпись, у файла название, а у группы ещё и категория.
        Assert.Equal([("", "Записка.txt"), ("", "Лисёнок прыгает"), ("", "Фотография"), ("", "Записка.txt")], shell.Places.Select(row => (row.Author, row.Preview)));
        Assert.All(shell.Places, row => Assert.Matches(@"^\d\d:\d\d$", row.Time));
        Assert.StartsWith("5 материалов", shell.About);

        shell.Place = Category(shell, "Лисы");
        Assert.Equal(("Лисы", "Лиса 10.jpg, Лиса 9.jpg, Прыжок.mp4"), (shell.Title, Names(shell)));
        shell.Place = Category(shell, "Без категории");
        Assert.Equal("Записка.txt", Names(shell));
    });

    [Fact]
    public Task Sections_leave_one_kind_and_the_panel_counts_them_all() => OnScreen(async () =>
    {
        var (device, _, shell) = await Filled();
        Assert.Equal(["Все чаты", "Фото", "Видео", "Музыка", "Файлы", "Сообщения"], shell.Sections.Select(tab => tab.Title));
        Assert.Equal(["5", "3", "1", "", "1", ""], shell.Sections.Select(tab => tab.Badge));
        Assert.Equal(["3 фотографии", "1 видео", "1 файл"], shell.Info.Rows.Select(row => row.Text));
        Assert.Equal(("Мой архив", true, "Закрытая группа, в ней только вы"), (shell.Info.Title, shell.Info.IsGroup, shell.Info.Secrecy));

        shell.OpenSectionCommand.Execute(Section.Videos);
        Assert.Equal((Section.Videos, "Прыжок.mp4"), (shell.Sections.Single(tab => tab.IsActive).Section, Names(shell)));
        // В списке остались только те, где видео есть.
        Assert.Equal(["Мой архив", "Лисы"], shell.Places.Select(row => row.Title));
        // Поиск ищет везде, а не только среди видео.
        shell.Search = "собаки";
        Assert.Equal("Пёс.jpg", Names(shell));
        shell.Search = "";
        shell.OpenSectionCommand.Execute(Section.All);
        Assert.Equal((Section.All, 5, 4), (shell.Section, Items(shell).Count, shell.Places.Count));

        shell.Place = Category(shell, "Лисы");
        Assert.Equal(("Лисы", false, true, "Категория в «Мой архив»"), (shell.Info.Title, shell.Info.IsGroup, shell.Info.IsCategory, shell.Info.Secrecy));
        Assert.Equal(["2 фотографии", "1 видео"], shell.Info.Rows.Select(row => row.Text));

        // Ненужный раздел убирают с полосы, и если он был открыт, снова видно всё.
        shell.OpenSectionCommand.Execute(Section.Photos);
        device.Engine.Options.Update(options => options with { HiddenSections = [Section.Photos, Section.Music] });
        shell.Refresh();
        Assert.Equal(["Все чаты", "Видео", "Файлы", "Сообщения"], shell.Sections.Select(tab => tab.Title));
        Assert.Equal(Section.All, shell.Section);
    });

    [Fact]
    public Task An_unfinished_message_waits_behind_the_lock() => OnScreen(async () =>
    {
        const string secret = "Недописанное и совершенно секретное";
        var (device, _, shell) = await Filled();
        shell.Place = Category(shell, "Лисы");
        shell.Typed = secret;
        shell.Place = Category(shell, "Собаки");
        shell.Typed = "другое";
        var file = Path.Combine(device.Folder, "typed.bin");
        await Until(() => File.Exists(file), "черновик на диске");
        Assert.False(Contents(file).AsSpan().IndexOf(System.Text.Encoding.UTF8.GetBytes(secret)) >= 0);

        // Архив запирается сам, без кнопки. Пока он заперт, черновик не прочитать.
        shell.Dispose();
        device.Engine.Lock();
        Assert.Empty(device.Engine.Typed.Load());
        Assert.True(device.Engine.Keys.Unlock(Device.Password));
        await Until(() => device.Engine.Catalog.IsOpen, "каталог открыт");
        var again = Open(device);
        again.Place = Category(again, "Лисы");
        Assert.Equal(secret, again.Typed);
        again.Place = Category(again, "Собаки");
        Assert.Equal("другое", again.Typed);

        // Отправленное и стёртое больше не вспоминается. Кнопка замка сохраняет сразу, не дожидаясь паузы.
        again.SendCommand.Execute(null);
        again.Place = Category(again, "Лисы");
        again.Typed = "";
        again.LockCommand.Execute(null);
        Assert.False(File.Exists(file));
    });

    [Fact]
    public void A_long_text_is_cut_between_letters()
    {
        Assert.Empty(ItemCard.PartsOf(""));
        Assert.Equal([5000 - 4096], ItemCard.PartsOf(new string('ы', 5000)).Skip(1).Select(part => part.Length));
        // Лисёнок занимает две буквы и стоит как раз на границе.
        var text = new string('ы', 4095) + "🦊" + "хвост";
        Assert.Equal([new string('ы', 4095), "🦊хвост"], ItemCard.PartsOf(text));
    }

    [Fact]
    public Task Messages_are_written_encrypted_and_read_by_another_device() => OnScreen(async () =>
    {
        const string secret = "Код от калитки совершенно секретный";
        var (device, chat, shell) = await Filled();
        shell.Place = Category(shell, "Лисы");
        shell.Typed = "  недописанное";
        // Черновик у каждой категории свой.
        shell.Place = Category(shell, "Собаки");
        Assert.Equal(("", false), (shell.Typed, shell.HasTyped));
        shell.OpenSectionCommand.Execute(Section.Photos);
        shell.Typed = $"  {secret} \r\n вторая строка ";
        shell.SendCommand.Execute(null);
        Assert.Equal(("", Section.All), (shell.Typed, shell.Section));
        var row = Assert.IsType<TextRow>(shell.Feed.Rows[^1]);
        // Внутри категории её название над сообщением не нужно.
        Assert.Equal(($"{secret} \n вторая строка", null, true), (row.Item.Comment, row.Emblem, row.Item.IsNote));
        Assert.StartsWith(secret, Category(shell, "Собаки").Preview);
        shell.Place = Category(shell, "Лисы");
        Assert.Equal("  недописанное", shell.Typed);

        // То же самое ещё раз: одинаковые сообщения не повторы.
        shell.Typed = "да";
        shell.SendCommand.Execute(null);
        shell.Typed = "да";
        shell.SendCommand.Execute(null);
        await Sent(device);
        shell.Refresh();
        Assert.Equal(2, shell.Feed.Rows.OfType<TextRow>().Count(note => note.Item.Comment == "да"));
        Assert.Equal("3", shell.Sections.Single(tab => tab.Section == Section.Notes).Badge);

        // На сервере и на диске только шифр.
        var needle = System.Text.Encoding.UTF8.GetBytes(secret);
        foreach (var file in Directory.EnumerateFiles(Home, "*", SearchOption.AllDirectories)) Assert.False(Contents(file).AsSpan().IndexOf(needle) >= 0, file);

        var phone = await NewDevice("второй компьютер");
        phone.Engine.Keys.Import(device.Engine.Keys.Export(Device.Password), Device.Password, Device.Password);
        await phone.Connect(chat);
        await Until(() => phone.Archive(chat).Items.Count == 8, "сообщения на втором устройстве");
        var note = phone.Archive(chat).Items[row.Item.Id].Card;
        Assert.Equal((row.Item.Comment, true), (note.Comment, note.IsNote));
        // Внутри лежит тот же текст: его прочитает и программа, которая о сообщениях ещё не знает.
        Assert.Equal(row.Item.Comment, System.Text.Encoding.UTF8.GetString(phone.Read(chat, note)));

        // Исправить и удалить можно, как и всё остальное.
        await device.Engine.Edit(chat.ChatId, note.Id, card => card with { Comment = "Код сменили" });
        await See(shell, () => Category(shell, "Собаки").Preview == "Код сменили", "исправленное видно");
        await device.Engine.Erase(chat.ChatId, device.Archive(chat).Items[note.Id].Card);
        await See(shell, () => Category(shell, "Собаки").Preview == "Фотография", "удалённого больше нет");
    });

    [Fact]
    public Task Only_real_changes_are_announced_to_the_window() => OnScreen(async () =>
    {
        var (device, _, shell) = await Filled();
        shell.Refresh();
        var heard = new List<string?>();
        shell.PropertyChanged += (_, change) => heard.Add(change.PropertyName);
        // На эти перемены лента отвечает прыжком в самый низ. Другая ширина окна и открытые сведения не повод.
        shell.Fit(700);
        shell.ShowsInfo = true;
        device.Engine.Options.Update(options => options with { Volume = 0.3, Scale = 135 });
        shell.Refresh();
        shell.OpenGalleryCommand.Execute(Section.Photos);
        shell.SortAsCommand.Execute(SortBy.Size);
        Assert.DoesNotContain(heard, name => name is nameof(ShellModel.Search) or nameof(ShellModel.GroupsPictures) or nameof(ShellModel.Place) or nameof(ShellModel.Section));
        Assert.Contains(nameof(ShellModel.Sort), heard);
        shell.GroupsPictures = true;
        Assert.Contains(nameof(ShellModel.GroupsPictures), heard);
    });

    [Fact]
    public Task Reminders_stand_where_a_pinned_message_would() => OnScreen(async () =>
    {
        var (device, _, shell) = await Filled();
        await See(shell, () => shell.Tip == Tip.Key, "напоминание о ключе");
        shell.OpenTipCommand.Execute(null);
        Asked<RecoveryModel>();
        shell.HideTipCommand.Execute(null);
        Assert.Equal(Tip.Insurance, shell.Tip);
        shell.HideTipCommand.Execute(null);
        await Asked<QuestionModel>().AgreeCommand.ExecuteAsync(null);
        shell.Refresh();
        Assert.Null(shell.Tip);
        // О ключе программа напомнит в другой раз: он так и не сохранён.
        Assert.True(shell.NeedsKeySaved);
        Assert.True(device.Engine.Options.Current.NoInsurance);
    });

    [Fact]
    public Task The_gallery_lies_in_the_panel_like_in_a_profile() => OnScreen(async () =>
    {
        var (device, chat, shell) = await Filled();
        string Month(string name, int year) => $"[{name}{(DateTime.Today.Year == year ? "" : $" {year}")}]";
        shell.ShowsInfo = true;
        Assert.False(shell.Gallery.IsOpen);
        // «3 фотографии»: плитки по месяцам, а лента посередине остаётся какой была.
        shell.OpenGalleryCommand.Execute(shell.Info.Rows[0].Section);
        Assert.Equal(("Фотографии", true, true), (shell.Gallery.Title, shell.Gallery.IsOpen, shell.IsFeed));
        Assert.Equal($"{Month("Декабрь", 2026)} Лиса 10.jpg+Лиса 9.jpg {Month("Май", 2025)} Пёс.jpg", Shelf(shell));
        Assert.Equal(5, Items(shell).Count);

        // Порядок и вид строками. Повторный выбор порядка переворачивает его.
        shell.SortAsCommand.Execute(SortBy.Size);
        Assert.Equal("Лиса 9.jpg+Пёс.jpg+Лиса 10.jpg", Shelf(shell));
        shell.SortAsCommand.Execute(SortBy.Name);
        shell.GalleryAsList = true;
        // «Лиса 9» раньше «Лиса 10»: числа сравниваются как числа. Снимок с подписью стоит по ней.
        Assert.Equal("Лиса 9.jpg Пёс.jpg Лиса 10.jpg", Shelf(shell));
        Assert.All(shell.Gallery.Rows, row => Assert.IsType<ItemModel>(row));
        shell.SortAsCommand.Execute(SortBy.Name);
        Assert.Equal("Лиса 10.jpg Пёс.jpg Лиса 9.jpg", Shelf(shell));
        shell.SortAsCommand.Execute(SortBy.Date);
        shell.GalleryAsList = false;

        // В категории её снимки, а там, где снимков нет, снова видны сведения.
        shell.Place = Category(shell, "Лисы");
        Assert.Equal($"{Month("Декабрь", 2026)} Лиса 10.jpg+Лиса 9.jpg", Shelf(shell));
        shell.Place = Category(shell, "Без категории");
        Assert.Equal((false, 0), (shell.Gallery.IsOpen, shell.Gallery.Rows.Count));
        shell.Place = shell.Places[0];

        // Нажатие листает только галерею, хотя в ленте рядом и видео.
        shell.OpenGalleryCommand.Execute(Section.Photos);
        shell.OpenListedCommand.Execute(shell.Gallery.Items[1]);
        Assert.Equal(("Лиса 9.jpg", "2 из 3"), (shell.Viewer!.Title, shell.Viewer.Place));
        shell.CloseViewer();

        // Выбирать можно и в галерее, даже если на полосе слева открыт другой раздел.
        shell.OpenSectionCommand.Execute(Section.Videos);
        Assert.Equal((1, 3), (Items(shell).Count, shell.Gallery.Items.Count));
        shell.TogglePickedCommand.Execute(shell.Gallery.Items[2]);
        Assert.Equal("Выбрано: 1", shell.PickedText);
        shell.PickAllCommand.Execute(null);
        Assert.Equal("Выбрано: 3", shell.PickedText);
        shell.CloseGalleryCommand.Execute(null);
        Assert.Equal((false, false), (shell.IsPicking, shell.Gallery.IsOpen));

        // Отсюда же видно, что было рядом: раздел на полосе уступает.
        shell.OpenGalleryCommand.Execute(Section.Photos);
        FeedRow? found = null;
        shell.Feed.Revealed += row => found = row;
        shell.ShowInFeedCommand.Execute(shell.Gallery.Items[2]);
        Assert.Equal((Section.All, "Пёс.jpg", true), (shell.Section, ((MessageRow)found!).Items[0].Name, shell.Gallery.IsOpen));

        // Сообщения строками, и нажатие показывает своё в ленте.
        shell.Typed = "записка себе";
        shell.SendCommand.Execute(null);
        shell.OpenGalleryCommand.Execute(Section.Notes);
        Assert.Equal(("Сообщения", false), (shell.Gallery.Title, shell.Gallery.CanTile));
        shell.OpenListedCommand.Execute(shell.Gallery.Items.Single());
        Assert.IsType<TextRow>(found);

        // Удалили последнее, и показывать больше нечего.
        await device.Engine.Erase(chat.ChatId, shell.Gallery.Items.Single().Card);
        shell.Refresh();
        Assert.False(shell.Gallery.IsOpen);
        shell.OpenGalleryCommand.Execute(Section.Files);
        shell.ShowsInfo = false;
        Assert.False(shell.Gallery.IsOpen);
    });

    [Theory]
    [InlineData("Tiles", "Type")]
    [InlineData("List", "Size")]
    public Task Settings_of_older_versions_are_not_lost(string view, string sort) => OnScreen(async () =>
    {
        // До версии 1.6 галерея и порядок «по типу» выбирались для самой ленты.
        var path = Path.Combine(Home, "settings.json");
        File.WriteAllText(path, $$"""{ "Theme": "Dark", "View": "{{view}}", "Sort": "{{sort}}", "SortBackwards": false, "Volume": 0.4, "KeySaved": true }""");
        var options = new OptionsStore(path);
        Assert.Equal((ThemeChoice.Dark, 0.4, true), (options.Current.Theme, options.Current.Volume, options.Current.KeySaved));
        await Task.CompletedTask;
    });

    [Fact]
    public Task Search_finds_by_words_and_days() => OnScreen(async () =>
    {
        var (_, _, shell) = await Filled();
        foreach (var (text, found) in new[]
        {
            ("река", ""), ("реки", "Лиса 10.jpg"), ("лисенок", "Прыжок.mp4"), ("ЛИСЫ", "Лиса 10.jpg, Лиса 9.jpg, Прыжок.mp4"), ("собаки", "Пёс.jpg"), ("пес", "Пёс.jpg"),
            ("06.05.2025", "Пёс.jpg"), ("6 мая 2025", "Пёс.jpg"), ("ноябрь", "Прыжок.mp4"), ("декабрь лиса", "Лиса 10.jpg, Лиса 9.jpg"), ("2024", "Записка.txt"), ("видео", "Прыжок.mp4"),
        })
        {
            shell.Search = text;
            Assert.True(Names(shell) == found, $"«{text}»: {Names(shell)}");
        }
        Assert.False(shell.CanAttach);
        shell.Search = "лисы";
        // Над найденным месяцы, а в самих строках видно, из какой оно категории.
        Assert.Equal(2, shell.Rows.OfType<HeadingRow>().Count());
        Assert.All(Items(shell), item => Assert.StartsWith("Лисы, ", item.About));
        shell.Search = "";
        Assert.Equal(5, Items(shell).Count);
    });

    [Fact]
    public Task Several_items_are_moved_and_deleted_at_once() => OnScreen(async () =>
    {
        var (device, chat, shell) = await Filled();
        foreach (var item in Items(shell).Where(item => item.Name.StartsWith("Лиса"))) shell.TogglePicked(item);
        Assert.Equal("Выбрано: 2", shell.PickedText);
        // Пока что-то выбрано, нажатие выбирает, а не открывает.
        shell.OpenItemCommand.Execute(Items(shell).Single(item => item.Name == "Пёс.jpg"));
        Assert.Equal((3, null), (shell.Picked, shell.Viewer));
        shell.MovePickedCommand.Execute(null);
        var move = Asked<MoveModel>();
        Assert.Equal(["Без категории", "Лисы", "Собаки"], move.Shelves.Select(shelf => shelf.Text));
        await move.MoveCommand.ExecuteAsync(move.Shelves.Single(shelf => shelf.Text == "Собаки"));
        Assert.Equal(("", false), (move.Error, shell.IsPicking));
        shell.Refresh();
        Assert.Equal(["1", "3"], new[] { "Лисы", "Собаки" }.Select(name => Category(shell, name).Count));
        await Sent(device);

        shell.Place = Category(shell, "Собаки");
        shell.PickAllCommand.Execute(null);
        shell.DeletePickedCommand.Execute(null);
        var question = Asked<QuestionModel>();
        Assert.Contains("Удалить 3 материала", question.Title);
        Assert.Equal(5, device.Archive(chat).Items.Count);
        await question.AgreeCommand.ExecuteAsync(null);
        await See(shell, () => device.Archive(chat).Items.Count == 2, "удалено");
        // Остались две категории, видео и записка: по карточке на каждую и по файлу на материал.
        await Until(() => chat.Messages.Count == 6, "в Telegram не осталось ни файлов, ни прежних карточек");
    });

    [Fact]
    public Task A_removed_category_keeps_its_items() => OnScreen(async () =>
    {
        var (device, chat, shell) = await Filled();
        shell.ChangeCategoryCommand.Execute(Category(shell, "Лисы"));
        var name = Asked<CategoryModel>();
        Assert.Equal("Л", name.Emblem.Sign);
        name.PickIconCommand.Execute("🦊");
        name.Name = "собаки";
        await name.SaveCommand.ExecuteAsync(null);
        Assert.Contains("уже есть", name.Error);
        name.Name = "Рыжие";
        await name.SaveCommand.ExecuteAsync(null);
        shell.Refresh();
        Assert.Equal(("3", "🦊", true), (Category(shell, "Рыжие").Count, Category(shell, "Рыжие").Emblem!.Sign, Category(shell, "Рыжие").Emblem!.IsOwn));

        // Вместо эмодзи своя картинка: от широкой остаётся середина.
        shell.ChangeCategoryCommand.Execute(Category(shell, "Рыжие"));
        var look = Asked<CategoryModel>();
        look.TakePicture(Path.Combine(Home, "нет такой.jpg"));
        Assert.Contains("не получилось", look.Error);
        look.TakePicture(Path.Combine(AppContext.BaseDirectory, "vectors", "media", "turned.jpg"));
        Assert.Equal(("", look.Emblem.Picture!.PixelWidth), (look.Error, look.Emblem.Picture.PixelHeight));
        await look.SaveCommand.ExecuteAsync(null);
        await See(shell, () => Category(shell, "Рыжие").Emblem!.Picture is not null, "картинка на кружке категории");
        shell.RemoveCategoryCommand.Execute(Category(shell, "Рыжие"));
        await Asked<QuestionModel>().AgreeCommand.ExecuteAsync(null);
        shell.Refresh();
        Assert.Equal(["Собаки", "Без категории"], shell.Places.OfType<CategoryRow>().Select(row => row.Title));
        Assert.Equal("4", Category(shell, "Без категории").Count);
        Assert.Equal(5, device.Archive(chat).Items.Count);
    });

    [Fact]
    public Task Chosen_files_go_where_they_were_told_and_repeats_are_named() => OnScreen(async () =>
    {
        var (device, chat, shell) = await Filled();
        shell.Place = Category(shell, "Собаки");
        var folder = Directory.CreateDirectory(Path.Combine(Home, "папка", "внутри")).FullName;
        File.WriteAllBytes(Path.Combine(folder, "Щенок.jpg"), Content("Щенок.jpg", 4000));
        shell.Accept([Path.Combine(Home, "папка"), Source("Лиса 9.jpg", 7000)]);
        var import = Asked<ImportModel>();
        Assert.Equal(("Добавить 2 файла", "Собаки", false), (import.Title, import.Shelf.Text, import.IsSingle));
        import.Date = "31 февраля";
        import.SendCommand.Execute(null);
        Assert.NotEqual("", import.Error);
        (import.Date, import.Comment) = ("01.12.2023", "  во дворе ");
        // Один из файлов исчез, пока окошко было открыто.
        shell.Accept([Source("Пропажа.jpg", 1000)]);
        var second = Asked<ImportModel>();
        File.Delete(Source("Пропажа.jpg", 1000));
        import.SendCommand.Execute(null);
        second.SendCommand.Execute(null);
        await Until(() => device.Engine.Importer.Report is not null, "всё обработано");
        var summary = device.Engine.Importer.Report!;
        shell.Refresh();
        var puppy = device.Item(chat, "Щенок.jpg")!;
        Assert.Equal(("во дворе", "01.12.2023", "Собаки"), (puppy.Comment, Words.Date(puppy.Created), device.Archive(chat).Categories[puppy.Category].Card.Name));
        Assert.Equal(6, device.Archive(chat).Items.Count);
        // Журнал сбоев открыт, поэтому названий в нём быть не должно.
        var log = Path.Combine(device.Folder, "errors.log");
        Assert.DoesNotContain("Пропажа", File.Exists(log) ? File.ReadAllText(log) : "");
    });

    [Fact]
    public Task The_viewer_shows_only_media_and_forgets_everything_when_closed() => OnScreen(async () =>
    {
        var (device, _, shell) = await Filled();
        // Файл, который нечем показать, открывает свои сведения.
        shell.OpenItemCommand.Execute(Items(shell).Single(item => item.Name == "Записка.txt"));
        Assert.Contains("файл, 300 Б", Asked<EditModel>().Facts);
        Assert.Null(shell.Viewer);
        shell.OpenItemCommand.Execute(Items(shell)[1]);
        var viewer = shell.Viewer!;
        Assert.Equal(("Лиса 9.jpg", "2 из 4", true, true), (viewer.Title, viewer.Place, viewer.HasPrevious, viewer.HasNext));
        // Содержимое в тесте не настоящая картинка, и программа честно об этом говорит.
        await Until(() => viewer.Error.Length > 0, "сказано, что картинка не открывается");
        Assert.Contains("не умеет открывать", viewer.Error);
        viewer.PreviousCommand.Execute(null);
        Assert.Equal((false, "Лиса 10.jpg"), (viewer.HasPrevious, viewer.Title));

        device.Engine.Lock();
        shell.Dispose();
        Assert.Null(shell.Viewer);
        Assert.Empty(shell.Rows);
        Assert.Empty(shell.Places);
    });

    [Fact]
    public Task Folders_are_made_by_one_button() => OnScreen(async () =>
    {
        var (device, chat, shell) = await Filled();
        shell.Place = Category(shell, "Лисы");
        // Папок ещё нет, поэтому кнопка сначала предлагает их сделать.
        shell.OpenFolderCommand.Execute(null);
        var folders = Asked<FoldersModel>();
        Assert.Equal((true, true), (folders.IsOff, folders.ToBin));
        Assert.EndsWith(@"МедиаСейф\Мой архив\Лисы", folders.Example);
        folders.Take(@"C:\Windows");
        Assert.Contains("папка Windows", folders.Error);
        // Временная папка Windows для архива не годится, поэтому здесь папка рядом с самими тестами, а если и они лежат во временной, то общая.
        var place = Places.Refusal(AppContext.BaseDirectory) is null ? AppContext.BaseDirectory : Environment.GetFolderPath(Environment.SpecialFolder.CommonDocuments);
        var disk = Directory.CreateDirectory(Path.Combine(place, "диск-" + Guid.NewGuid().ToString("n")[..8])).FullName;
        folders.Take(disk);
        var root = Path.Combine(disk, "МедиаСейф");
        Assert.Equal(("", root), (folders.Error, folders.Root));
        folders.TurnOnCommand.Execute(null);
        Assert.True(folders.IsOn);
        await Until(() => Directory.Exists(Path.Combine(root, "Мой архив", "Собаки")), "папки появились");
        Assert.Equal(Path.Combine(root, "Мой архив", "Лисы"), device.Engine.Folders.PathOf(chat.ChatId, ((CategoryRow)shell.Place!).Id));
        folders.Erase = true;
        Assert.True(device.Engine.Options.Current.Folders!.Erase);

        folders.TurnOffCommand.Execute(null);
        await Asked<QuestionModel>().AgreeCommand.ExecuteAsync(null);
        Assert.Null(device.Engine.Options.Current.Folders);
        Assert.True(Directory.Exists(root));
        await Task.Delay(300);
        Directory.Delete(disk, recursive: true);
    });

    [Fact]
    public Task Insurance_is_offered_and_a_deleted_group_is_rescued() => OnScreen(async () =>
    {
        var (device, chat, shell) = await Filled();
        await See(shell, () => shell.NeedsInsurance, "предложена страховка");
        shell.OpenInsuranceCommand.Execute(null);
        var insurance = Asked<InsuranceModel>();
        var row = Assert.Single(insurance.Rows);
        Assert.Equal(("Не застрахована", false), (row.State, row.IsInsured));
        await insurance.InsureCommand.ExecuteAsync(row);
        Assert.Equal(("", true), (insurance.Error, row.IsInsured));
        await Until(() =>
        {
            insurance.Refresh();
            return row.State.StartsWith("Застрахована");
        }, "всё скопировано");
        await See(shell, () => !shell.NeedsInsurance && ((ArchiveRow)shell.Places[0]).IsInsured, "предложение исчезло");

        // Запасную группу среди обычных не предлагаем.
        var picker = new PickerModel(device.Engine);
        await picker.Load();
        Assert.DoesNotContain(picker.Rows, known => known.Title.Contains("запасная"));

        // Группу удалили целиком в самом Telegram.
        device.Td.DeleteByHand(chat);
        await See(shell, () => shell.Status.Action == StatusAction.Rescue, "программа заметила беду");
        shell.Status.ActCommand.Execute(null);
        var question = Asked<QuestionModel>();
        await question.AgreeCommand.ExecuteAsync(null);
        Assert.Equal("", question.Error);
        await See(shell, () => Items(shell).Count == 5, "всё на месте");
        await See(shell, () => shell.Status.Action == StatusAction.None, $"беды больше нет, а видно: {shell.Status.Title} {shell.Status.Text}");
        Assert.Equal("Мой архив", shell.Places[0].Title);
        Assert.Equal(3, shell.Places.OfType<CategoryRow>().Count());
    });

    [Fact]
    public Task A_damaged_photo_is_called_damaged() => OnScreen(async () =>
    {
        var (device, chat) = await NewArchive();
        var shell = Open(device);
        var photo = Assert.IsType<PackResult.Packed>(await device.Pack(chat, Path.Combine(AppContext.BaseDirectory, "vectors", "media", "turned.jpg"), new Draft("Настоящий снимок.jpg"))).Item;
        await Sent(device);
        await See(shell, () => Items(shell).Count == 1, "снимок на экране");
        shell.OpenItemCommand.Execute(Items(shell)[0]);
        await Until(() => shell.Viewer!.Photo is not null, "целый снимок открылся");
        Assert.Equal("", shell.Viewer!.Error);
        shell.CloseViewer();

        device.Engine.Cache.Clear();
        var stored = Cloud.PathOf(chat, chat.Messages.First(message => message.Name == DocName.Data(photo.Id, 0).ToString()).Id);
        var data = File.ReadAllBytes(stored);
        data[data.Length / 2] ^= 1;
        File.WriteAllBytes(stored, data);
        shell.OpenItemCommand.Execute(Items(shell)[0]);
        await Until(() => shell.Viewer!.Error.Length > 0, "сказано о повреждении");
        Assert.Equal((null, "Файл повреждён или зашифрован другим ключом. Показать его нельзя."), (shell.Viewer!.Shown, shell.Viewer.Error));
    });

    [Fact]
    public Task A_copy_is_saved_only_when_it_is_whole() => OnScreen(async () =>
    {
        var (device, chat, shell) = await Filled();
        var target = Directory.CreateDirectory(Path.Combine(Home, "копии")).FullName;
        File.WriteAllText(Path.Combine(target, "Пёс.jpg"), "чужой файл");
        var dog = Items(shell).Single(item => item.Name == "Пёс.jpg");
        var files = ShellModel.Spread([dog, dog], target);
        Assert.Equal(["Пёс (2).jpg", "Пёс (3).jpg"], files.Select(file => Path.GetFileName(file.Item2)));
        await device.Engine.Saver.Save(chat.ChatId, dog.Card, files[0].Item2, _ => { }, default);
        Assert.Equal(Content("Пёс.jpg", 6000), File.ReadAllBytes(files[0].Item2));
        Assert.Equal(dog.Card.Created.UtcDateTime, File.GetLastWriteTimeUtc(files[0].Item2));

        device.Engine.Cache.Clear();
        var stored = Cloud.PathOf(chat, chat.Messages.First(message => message.Name == DocName.Data(dog.Id, 0).ToString()).Id);
        var data = File.ReadAllBytes(stored);
        data[^20] ^= 1;
        File.WriteAllBytes(stored, data);
        await Assert.ThrowsAsync<SealBrokenException>(() => device.Engine.Saver.Save(chat.ChatId, dog.Card, files[1].Item2, _ => { }, default));
        Assert.Equal(2, Directory.GetFiles(target).Length);
        Assert.Equal("CON_ф_.txt", ShellModel.CleanName("CON:ф?.txt"));
    });
}

/// <summary>Замок и первый запуск.</summary>
public sealed class LockTests : LabTests
{
    [Fact]
    public async Task Without_anyone_at_the_computer_the_archive_locks_itself()
    {
        var chat = Cloud.AddChat("Мой архив");
        var device = await NewDevice();
        device.Engine.Keys.Create(Device.Password);
        await device.Connect(chat);
        await Pack(device, chat, Source("Лиса.jpg"));
        device.Engine.Options.Update(options => options with { LockAfterMinutes = 1 });
        var done = new TaskCompletionSource();
        var screen = new Thread(() =>
        {
            try
            {
                var model = new AppModel(device.Engine, new Themes(device.Engine.Options, () => false), new FastTime(60));
                Assert.IsType<ShellModel>(model.Screen);
                var frame = new DispatcherFrame();
                var watch = new DispatcherTimer(TimeSpan.FromMilliseconds(50), DispatcherPriority.Background, (_, _) =>
                {
                    if (model.Screen is LockModel) frame.Continue = false;
                }, Dispatcher.CurrentDispatcher);
                new DispatcherTimer(TimeSpan.FromSeconds(8), DispatcherPriority.Background, (_, _) => frame.Continue = false, Dispatcher.CurrentDispatcher).Start();
                Dispatcher.PushFrame(frame);
                watch.Stop();
                var locked = Assert.IsType<LockModel>(model.Screen);
                Assert.True(model.HasSecrets);
                Assert.Empty(device.Engine.Catalog.All);

                // Неверный пароль не открывает, верный возвращает всё на место.
                frame = new DispatcherFrame();
                locked.Rejected += () => frame.Continue = false;
                SynchronizationContext.SetSynchronizationContext(new DispatcherSynchronizationContext());
                locked.Unlock("не тот пароль").Watch("Тест");
                Dispatcher.PushFrame(frame);
                Assert.Equal("Пароль не подошёл.", locked.Error);
                device.Engine.Options.Update(options => options with { LockAfterMinutes = 0 });
                frame = new DispatcherFrame();
                model.PropertyChanged += (_, change) => frame.Continue &= change.PropertyName != nameof(AppModel.Screen);
                locked.Unlock(Device.Password).Watch("Тест");
                Dispatcher.PushFrame(frame);
                Assert.Single(Assert.IsType<ShellModel>(model.Screen).Places.OfType<ArchiveRow>());
                done.SetResult();
            }
            catch (Exception e)
            {
                done.SetException(e);
            }
        }) { IsBackground = true };
        screen.SetApartmentState(ApartmentState.STA);
        screen.Start();
        await done.Task.WaitAsync(TimeSpan.FromSeconds(30));
    }

    [Fact]
    public async Task What_was_still_being_encrypted_is_not_lost_when_the_archive_locks()
    {
        var (device, chat) = await NewArchive();
        Assert.True(device.Engine.Importer.Add([.. Enumerable.Range(0, 6).Select(number => new ImportJob(chat.ChatId, Source($"Видео {number}.mp4", 6_000_000), new Draft($"Видео {number}.mp4")))]));
        await Until(() => device.Engine.Importer.View is { Number: >= 2 }, "шифрование идёт");
        device.Engine.Lock();
        Assert.False(device.Engine.Importer.IsBusy && device.Engine.Keys.Key is not null);
        await Until(() => !device.Engine.Importer.IsBusy, "всё зашифровано");
        await Sent(device);
        device.Engine.Keys.Unlock(Device.Password);
        await Until(() => device.Archive(chat).Items.Count == 6, "все шесть видны после открытия");
        Assert.Equal(Content("Видео 5.mp4", 6_000_000), device.Read(chat, device.Item(chat, "Видео 5.mp4")!));
        // Повторы находятся и после этого.
        Assert.IsType<PackResult.Duplicate>(await device.Pack(chat, Source("Видео 3.mp4", 6_000_000), new Draft("ещё раз")));
    }

    [Fact]
    public async Task A_queue_that_the_catalogue_did_not_remember_is_still_visible()
    {
        var (device, chat) = await NewArchive();
        device.Engine.Catalog.Save();
        Cloud.FateOf = _ => new Fate.StopAt(1000);
        await Pack(device, chat, Source("Лиса.jpg"));
        // Программа исчезла раньше, чем записала каталог.
        await device.Crash();
        await device.Start();
        device.Engine.Keys.Unlock(Device.Password);
        Assert.NotNull(device.Item(chat, "Лиса.jpg"));
    }

    [Fact]
    public async Task Starting_again_keeps_the_old_key_aside()
    {
        var (device, _) = await NewArchive();
        var recovery = device.Engine.Keys.Export("п");
        device.Engine.Keys.SetAside();
        Assert.Equal(LockState.Empty, device.Engine.Keys.State);
        Assert.Single(Directory.GetFiles(device.Folder, "key.bin.*.old"));
        Assert.True(device.Engine.Keys.Import(recovery, "п", "новый пароль"));
        Assert.Equal((true, false), (device.Engine.Keys.IsRight("новый пароль"), device.Engine.Keys.IsRight(Device.Password)));
        Assert.True(device.Engine.Keys.ChangePassword("новый пароль", "ещё новее"));
        device.Engine.Lock();
        Assert.Equal((false, true), (device.Engine.Keys.Unlock("новый пароль"), device.Engine.Keys.Unlock("ещё новее")));
    }
}

public sealed class WordsTests
{
    [Theory]
    [InlineData("26.12.2026", "26.12.2026 00:00")]
    [InlineData(" 6.1.26 9:05 ", "06.01.2026 09:05")]
    [InlineData("26.12.2026, 15:30", "26.12.2026 15:30")]
    [InlineData("31.02.2026", null)]
    [InlineData("вчера", null)]
    public void Dates_are_read_the_way_people_write_them(string text, string? wanted) => Assert.Equal(wanted, Words.ParseDate(text) is { } date ? Words.Typed(date) : null);

    [Fact]
    public void Numbers_have_the_right_endings()
    {
        Assert.Equal(["1 материал", "2 материала", "5 материалов", "11 материалов", "21 материал"], new long[] { 1, 2, 5, 11, 21 }.Select(Words.Items));
        Assert.Equal(["0:07", "1:01:01", "12:05"], new[] { 7.9, 3661, 725 }.Select(Words.Length));
        Assert.Equal(["512 Б", "1,5 МБ", "22,4 МБ"], new long[] { 512, 1_572_864, 23_488_102 }.Select(Words.Size));
    }
}
