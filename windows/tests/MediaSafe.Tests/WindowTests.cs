using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;
using MediaSafe.Fakes;
using MediaSafe.Storage;
using MediaSafe.Ui;
using MediaSafe.Vault;
using Thumb = System.Windows.Controls.Primitives.Thumb;

namespace MediaSafe.Tests;

/// <summary>
/// Окно целиком, с настоящей разметкой. Что лежит под мышью, решает сама WPF, поэтому здесь видно то, чего не видят
/// остальные проверки: не накрыта ли лента невидимым слоем, как было до версии 1.3.2.
/// </summary>
public sealed class WindowTests : LabTests
{
    /// <summary>Один поток на все проверки: программа, от которой окно берёт оформление, в процессе может быть только одна.</summary>
    private static readonly Lazy<Dispatcher> Screen = new(() =>
    {
        var ready = new TaskCompletionSource<Dispatcher>();
        var screen = new Thread(() =>
        {
            SynchronizationContext.SetSynchronizationContext(new DispatcherSynchronizationContext(Dispatcher.CurrentDispatcher));
            var looks = new Application { ShutdownMode = ShutdownMode.OnExplicitShutdown }.Resources.MergedDictionaries;
            foreach (var name in new[] { "Light", "Logo", "Theme" }) looks.Add(new ResourceDictionary { Source = new Uri($"/MediaSafe;component/Ui/{name}.xaml", UriKind.Relative) });
            ready.SetResult(Dispatcher.CurrentDispatcher);
            Dispatcher.Run();
        }) { IsBackground = true, Name = "screen" };
        screen.SetApartmentState(ApartmentState.STA);
        screen.Start();
        return ready.Task.GetAwaiter().GetResult();
    });

    /// <summary>Работает в потоке окна.</summary>
    internal static async Task OnScreen(Func<Task> work) => await await Screen.Value.InvokeAsync(work);

    private async Task OnStage(Func<Stage, Task> work)
    {
        var (device, chat) = await NewArchive();
        await Screen.Value.Invoke(async () =>
        {
            using var stage = new Stage(device, chat);
            await Idle();
            await work(stage);
        });
    }

    private static IEnumerable<T> Inside<T>(DependencyObject at) where T : DependencyObject
    {
        for (var i = 0; i < VisualTreeHelper.GetChildrenCount(at); i++)
        {
            var child = VisualTreeHelper.GetChild(at, i);
            if (child is T found) yield return found;
            foreach (var inner in Inside<T>(child)) yield return inner;
        }
    }

    /// <summary>Окно достроило всё, что собиралось.</summary>
    private static async Task Idle() => await Dispatcher.Yield(DispatcherPriority.ApplicationIdle);

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public Task The_wheel_turns_the_feed_up_to_the_oldest_item(bool grouped) => OnStage(async stage =>
    {
        await stage.Group(grouped);
        Assert.Equal(stage.Feed.ScrollableHeight, stage.Feed.VerticalOffset, 1.0);
        // Сначала по щелчку, потом быстро, по три. Высота ещё не показанных строк известна лишь примерно, но всё, что
        // на экране, каждый раз должно сдвинуться одинаково: лента не прыгает, и ни один щелчок не пропадает.
        var one = 0.0;
        for (var turn = 0; turn < 500 && stage.Feed.VerticalOffset > 0; turn++)
        {
            var before = stage.Rows();
            var clicks = turn < 20 ? 1 : 3;
            await stage.Wheel(clicks);
            if (stage.Feed.VerticalOffset == 0) break;
            var moved = stage.Moved(before);
            if (turn == 0) one = moved.Average();
            Assert.True(one > 40 && moved.Count > 0 && moved.All(way => Math.Abs(way - one * clicks) < 1.5), $"поворот {turn}, щелчков {clicks}: строки сдвинулись на {string.Join(", ", moved)}");
        }
        Assert.Equal(0, stage.Feed.VerticalOffset);
        Assert.Contains(stage.Shell.Feed.Rows[0], stage.Rows().Keys);
    });

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public Task The_slider_follows_the_mouse_and_new_files_leave_the_feed_alone(bool grouped) => OnStage(async stage =>
    {
        await stage.Group(grouped);
        // Ползунок не должен быть короче того, за что удобно ухватиться.
        Assert.True(stage.Slider.ActualHeight >= 40, $"длина ползунка {stage.Slider.ActualHeight}");
        var from = stage.Center(stage.Slider).Y;
        for (var step = 0; step < 5; step++) Assert.True(await stage.Drag(-50), "ползунок не под мышью");
        Assert.InRange(stage.Center(stage.Slider).Y, from - 280, from - 220);

        var seen = stage.Rows();
        stage.Put("новый.mp4", DateTime.Now);
        stage.Shell.Refresh();
        await Idle();
        Assert.All(stage.Rows().Where(row => seen.ContainsKey(row.Key)), row => Assert.Equal(seen[row.Key], row.Value, 1.0));

        // Вернулись вниз, и лента снова сама показывает новое.
        for (var step = 0; step < 8; step++) await stage.Drag(50);
        stage.Put("самый новый.mp4", DateTime.Now.AddMinutes(5));
        stage.Shell.Refresh();
        await Idle();
        Assert.Equal(stage.Feed.ScrollableHeight, stage.Feed.VerticalOffset, 1.0);
        Assert.Contains(stage.Shell.Feed.Rows[^1], stage.Rows().Keys);
    });

    [Fact]
    public Task The_mouse_goes_to_what_is_shown() => OnStage(async stage =>
    {
        var last = stage.Shell.Feed.Rows.OfType<MessageRow>().Last().Items[^1];
        var picture = stage.ButtonOf(last);
        Assert.Same(picture, stage.ButtonUnder(stage.Center(picture)));
        Assert.Equal(("Messages", "Messages"), (stage.ListUnder(stage.Middle), stage.ListUnder(stage.Edge)));

        // Найденное ложится на место ленты, а потом она снова на виду.
        stage.Shell.Search = "mp4";
        await Idle();
        Assert.Equal(("Items", "Items"), (stage.ListUnder(stage.Middle), stage.ListUnder(stage.Edge)));
        await stage.Wheel(-1);
        Assert.True(stage.Found.VerticalOffset > 40, $"найденное сдвинулось на {stage.Found.VerticalOffset}");

        stage.Shell.Search = "";
        await Idle();
        Assert.Equal(("Messages", "Messages"), (stage.ListUnder(stage.Middle), stage.ListUnder(stage.Edge)));
        Assert.Equal(stage.Feed.ScrollableHeight, stage.Feed.VerticalOffset, 1.0);
    });

    [Theory]
    [InlineData(1146, 345, 3)]
    [InlineData(1320, 392, 4)]
    public Task The_gallery_in_the_panel_is_laid_out_like_in_telegram(double width, double panel, int across) => OnStage(async stage =>
    {
        stage.Widen(width);
        stage.Shell.ShowsInfo = true;
        await Idle();
        stage.Click(Inside<Button>(stage.Named("InfoSide")).Single(button => button.Content as string == "120 видео"));
        await Idle();
        Assert.Equal((panel, across, "Видео"), (stage.Named("InfoSide").ActualWidth, stage.Shell.Gallery.Across, stage.Shell.Gallery.Title));
        // Под мышью и правда плитка. Плитки квадратные, стоят вплотную и доходят почти до края панели.
        var tiles = Inside<Button>(stage.Named("Shelf")).Where(button => button.DataContext is ItemModel && button.Command is not null && button.ActualWidth > 60).ToList();
        var first = tiles.Take(across).ToList();
        Assert.Same(first[0], stage.ButtonUnder(stage.Center(first[0])));
        Assert.All(tiles, tile => Assert.Equal(tile.ActualWidth, tile.ActualHeight, 0.6));
        Assert.All(first.Zip(first.Skip(1)), pair => Assert.Equal(pair.First.ActualWidth + 2, pair.Second.TranslatePoint(default, pair.First).X, 0.6));
        Assert.InRange(panel - (first[0].ActualWidth + 2) * across, 2, 12);

        // Колесо над галереей крутит её, а лента стоит на месте.
        var place = stage.Feed.VerticalOffset;
        await stage.WheelOver(first[0], -3);
        Assert.True(stage.Gallery.VerticalOffset > 200, $"галерея сдвинулась на {stage.Gallery.VerticalOffset}");
        Assert.Equal(place, stage.Feed.VerticalOffset, 1.0);
        Assert.True(stage.SliderOf(stage.Gallery) is { IsVisible: true, ActualHeight: >= 40 }, "ползунок галереи");

        // Названия вместо плиток, порядок и дорога назад.
        stage.Shell.GalleryAsList = true;
        await Idle();
        Assert.Equal(0, stage.Gallery.VerticalOffset);
        Assert.True(Inside<Button>(stage.Named("Shelf")).First(button => button.DataContext is ItemModel && button.Command is not null).ActualWidth > panel - 10);
        var menu = stage.ButtonNamed("Порядок в галерее");
        Assert.Same(menu, stage.ButtonUnder(stage.Center(menu)));
        stage.Click(stage.ButtonNamed("Назад к сведениям"));
        await Idle();
        Assert.False(stage.Shell.Gallery.IsOpen);
        Assert.Contains(Inside<Button>(stage.Named("InfoSide")), button => button.IsVisible && button.Content as string == "120 видео");
    });

    [Fact]
    public Task Names_over_messages_are_seen_only_in_the_group() => OnStage(async stage =>
    {
        // Половина видео в категории «Лисы», половина без категории.
        var rows = Inside<ListBoxItem>(stage.Feed).Where(row => row is { IsVisible: true, DataContext: PictureRow }).ToList();
        Assert.Contains(rows, row => Named(row) == "Лисы");
        Assert.Contains(rows, row => Named(row) is null);
        // Одной ширины и вертикальные, и горизонтальные.
        Assert.Equal([430.0], rows.Select(row => ((PictureRow)row.DataContext).Width).Distinct());

        stage.Shell.Place = stage.Shell.Places.OfType<CategoryRow>().First();
        await Idle();
        rows = [.. Inside<ListBoxItem>(stage.Feed).Where(row => row is { IsVisible: true, DataContext: PictureRow })];
        Assert.NotEmpty(rows);
        Assert.All(rows, row => Assert.Null(Named(row)));

        static string? Named(ListBoxItem row) => Inside<TextBlock>(row).Single(text => text.Name == "From") is { IsVisible: true } name ? name.Text : null;
    });

    [Fact]
    public Task The_slider_is_there_whatever_is_shown() => OnStage(async stage =>
    {
        var shell = stage.Shell;
        foreach (var (what, prepare) in new (string, Action)[]
        {
            ("по одному", () => { }), ("альбомами", () => shell.GroupsPictures = true), ("со сведениями справа", () => shell.ShowsInfo = true), ("только видео", () => shell.OpenSectionCommand.Execute(Section.Videos)),
            ("одна категория", () => shell.Place = shell.Places.OfType<CategoryRow>().First()), ("снова всё подряд", () => (shell.GroupsPictures, shell.ShowsInfo, shell.Section) = (false, false, Section.All)),
        })
        {
            prepare();
            await Idle();
            Assert.True(stage.Slider is { IsVisible: true, ActualWidth: >= 10, ActualHeight: >= 40 }, what);
            Assert.True(stage.IsUnderMouse(stage.Slider), $"{what}: ползунок чем-то накрыт");
            var before = stage.Feed.VerticalOffset / stage.Feed.ScrollableHeight;
            Assert.True(await stage.Drag(-120), what);
            Assert.True(stage.Feed.VerticalOffset / stage.Feed.ScrollableHeight < before - 0.05, $"{what}: лента за ползунком не пошла");
        }
        shell.Search = "mp4";
        await Idle();
        Assert.True(stage.SliderOf(stage.Found) is { IsVisible: true, ActualHeight: >= 40 }, "найденное");
    });

    [Fact]
    public Task Details_on_the_side_do_not_move_the_feed() => OnStage(async stage =>
    {
        for (var turn = 0; turn < 12; turn++) await stage.Wheel(3);
        var before = stage.Rows();
        var (row, place) = before.OrderBy(known => known.Value).Last(known => known.Value <= 44);
        stage.Shell.ToggleInfoCommand.Execute(null);
        await Idle();
        await Idle();
        Assert.Equal((true, 345.0), (stage.Named("InfoSide").IsVisible, stage.Named("InfoSide").ActualWidth));
        // Лента стала уже, картинки меньше, но наверху то же самое сообщение.
        Assert.True(((PictureRow)stage.Shell.Feed.Rows.OfType<PictureRow>().First()).Width < 430);
        Assert.InRange(stage.Rows()[row], place, 44);
        // Панель закрыли, и всё вернулось почти на то же место: сдвиг меньше высоты плавающей даты.
        stage.Shell.ToggleInfoCommand.Execute(null);
        await Idle();
        await Idle();
        Assert.InRange(stage.Rows()[row], place - 44, place + 44);
    });

    [Fact]
    public Task Hundreds_of_new_items_at_once_leave_the_feed_in_place() => OnStage(async stage =>
    {
        for (var turn = 0; turn < 12; turn++) await stage.Wheel(3);
        var (row, place) = stage.Rows().OrderBy(known => known.Value).Last(known => known.Value <= 44);
        // Прочитался каталог: половина материалов старше того, на что смотрят, половина новее.
        for (var i = 0; i < 300; i++) stage.Put($"новый {i}.mp4", DateTime.Today.AddDays(i % 2 == 0 ? -40 : -1).AddMinutes(i));
        stage.Shell.Refresh();
        await Idle();
        await Idle();
        Assert.Equal(420, stage.Shell.Feed.Rows.OfType<MessageRow>().Count());
        Assert.InRange(stage.Rows()[row], place - 3, place + 3);
    });

    [Fact]
    public Task Letters_go_into_the_message_and_enter_sends_it() => OnStage(async stage =>
    {
        for (var turn = 0; turn < 12; turn++) await stage.Wheel(3);
        Assert.False(stage.View.Type(" "));
        Assert.True(stage.View.Type("П"));
        Assert.True(stage.View.Type("ривет"));
        await Idle();
        Assert.Equal(("Привет", true), (stage.Shell.Typed, stage.Shell.HasTyped));
        await stage.Press(Key.Enter);
        Assert.Equal("", stage.Shell.Typed);
        // Своё сообщение видно сразу, хотя ленту до этого прокрутили вверх.
        var row = Assert.IsType<TextRow>(stage.Shell.Feed.Rows[^1]);
        Assert.Equal("Привет", row.Item.Comment);
        Assert.Contains(row, stage.Rows().Keys);
        await stage.Press(Key.Enter);
        Assert.Same(row, stage.Shell.Feed.Rows[^1]);
    });

    [Fact]
    public Task Every_button_of_the_new_window_can_be_reached() => OnStage(async stage =>
    {
        stage.Shell.ShowsInfo = true;
        await Idle();
        foreach (var name in new[] { "Меню", "Все чаты", "Фото", "Видео", "Музыка", "Файлы", "Сообщения", "Новая категория или группа", "Запереть архив", "Найти", "Сведения", "Меню чата", "Добавить файлы", "Смайлики", "Закрыть сведения", "Скрыть напоминание" })
        {
            var button = stage.ButtonNamed(name);
            Assert.True(button == stage.ButtonUnder(stage.Center(button)), $"кнопка «{name}» чем-то накрыта");
        }
        // Раздел открывается нажатием, и строка в сведениях делает то же самое.
        stage.Click(stage.ButtonNamed("Видео"));
        await Idle();
        Assert.Equal(Section.Videos, stage.Shell.Section);
        stage.Click(stage.ButtonNamed("Все чаты"));
        await Idle();
        Assert.Equal((Section.All, "120 видео"), (stage.Shell.Section, stage.Shell.Info.Rows.Single().Text));
        // Меню выезжает поверх всего, и под мышью оказываются его строки.
        stage.Click(stage.ButtonNamed("Меню"));
        await Task.Delay(400);
        await Idle();
        Assert.True(stage.Shell.IsDrawerOpen);
        Assert.Same(stage.Named("Drawer"), stage.Holder(new Point(120, 300), "Drawer"));
    });

    [Fact]
    public async Task The_scale_enlarges_the_window_its_menus_and_pictures()
    {
        var (device, _) = await NewArchive();
        await OnScreen(async () =>
        {
            var themes = new Themes(device.Engine.Options, () => false);
            var model = new AppModel(device.Engine, themes, TimeProvider.System);
            var window = new MainWindow(model, themes, device.Engine.Options, hideSecrets: false) { WindowStartupLocation = WindowStartupLocation.Manual, Left = -20000, Top = -20000, Width = 1200, Height = 800, ShowActivated = false, ShowInTaskbar = false };
            window.Show();
            await Idle();
            var content = (FrameworkElement)window.Content;
            var (backdrop, menu) = (Inside<Backdrop>(content).First(), Inside<Button>(content).First(button => button.Name == "SortButton").ContextMenu!);
            var usual = Sharpness.Of(backdrop);
            foreach (var (scale, zoom) in new[] { (135, 1.35), (200, 2.0), (80, 0.8), (500, 2.0), (0, 1.0) })
            {
                device.Engine.Options.Update(options => options with { Scale = scale });
                await Idle();
                Assert.Equal(zoom, content.LayoutTransform.Value.M11);
                // Обои и видео рисуются сразу в нужном размере, а не растягиваются из мелких.
                Assert.Equal(usual * zoom, Sharpness.Of(backdrop), 0.01);
                menu.IsOpen = true;
                await Idle();
                Assert.Equal(zoom, menu.LayoutTransform.Value.M11);
                menu.IsOpen = false;
                await Idle();

                // Список выбора в настройках открывается поверх окна и тоже должен быть того же размера.
                model.Shell!.OpenSettingsCommand.Execute(null);
                ((OptionsModel)model.Dialog!).Page = OptionsPage.Privacy;
                await Idle();
                var choice = Inside<ComboBox>(content).First(box => box.IsVisible);
                choice.IsDropDownOpen = true;
                await Idle();
                var line = (ComboBoxItem)choice.ItemContainerGenerator.ContainerFromIndex(0);
                Assert.Equal(usual * zoom, Sharpness.Of(line), 0.01);
                choice.IsDropDownOpen = false;
                model.Dialog!.Close();
                await Idle();
            }
            window.Close();
        });
    }

    /// <summary>Главный экран в окне за краем монитора. В архиве 120 видео за двадцать дней, и сообщения в ленте разной высоты.</summary>
    private sealed class Stage : IDisposable
    {
        private readonly Device device;
        private readonly FakeChat chat;
        private readonly ShellView view;
        private readonly Window window;

        public Stage(Device device, FakeChat chat)
        {
            (this.device, this.chat) = (device, chat);
            var foxes = device.Engine.AddCategory(chat.ChatId, "Лисы");
            for (var i = 0; i < 120; i++) Put($"{i}.mp4", DateTime.Today.AddDays(-20 + i / 6).AddHours(10).AddSeconds(i % 6 * 3 + (i % 4 == 0 ? 400 : 0)), isTall: i % 3 == 0, category: i % 2 == 0 ? foxes : "");
            Shell = new ShellModel(device.Engine, new Themes(device.Engine.Options, () => false), _ => { }, (_, _) => { });
            Shell.Refresh();
            view = new ShellView { DataContext = Shell };
            window = new Window { Content = view, WindowStartupLocation = WindowStartupLocation.Manual, Left = -20000, Top = -20000, Width = 1146, Height = 793, ShowActivated = false, ShowInTaskbar = false };
            window.Show();
        }

        public ShellModel Shell { get; }
        public ShellView View => view;
        public ScrollViewer Feed => ScrollOf("Messages");
        public ScrollViewer Found => ScrollOf("Items");
        public ScrollViewer Gallery => ScrollOf("Shelf");
        public Thumb Slider => SliderOf(Feed);

        public Thumb SliderOf(ScrollViewer list) => Inside<Thumb>((ScrollBar)list.Template.FindName("PART_VerticalScrollBar", list)).Single();
        public FrameworkElement Named(string name) => (FrameworkElement)view.FindName(name);
        public Button ButtonNamed(string name) => Inside<Button>(view).First(button => button.IsVisible && System.Windows.Automation.AutomationProperties.GetName(button) == name);
        public bool IsUnderMouse(FrameworkElement part) => Under<FrameworkElement>(Center(part), found => found == part) is not null;

        /// <summary>Часть окна с таким именем, внутри которой лежит эта точка.</summary>
        public FrameworkElement? Holder(Point at, string name) => Under<FrameworkElement>(at, found => found.Name == name);

        public void Click(Button button) => button.Command!.Execute(button.CommandParameter);
        public void Widen(double width) => window.Width = width;

        public async Task Group(bool grouped)
        {
            Shell.GroupsPictures = grouped;
            await Idle();
        }

        /// <summary>Нажимает клавишу в строке сообщения.</summary>
        public async Task Press(Key key)
        {
            Named("Letter").RaiseEvent(new KeyEventArgs(Keyboard.PrimaryDevice, PresentationSource.FromVisual(view)!, Environment.TickCount, key) { RoutedEvent = Keyboard.PreviewKeyDownEvent });
            await Idle();
        }

        private FrameworkElement Place => (FrameworkElement)view.FindName("Feed");
        public Point Middle => Place.TranslatePoint(new Point(Place.ActualWidth / 2, Place.ActualHeight / 2), view);
        public Point Edge => Place.TranslatePoint(new Point(Place.ActualWidth - 6, Place.ActualHeight / 2), view);

        private ScrollViewer ScrollOf(string name) => view.FindName(name) is ItemsControl list ? (ScrollViewer)list.Template.FindName("Scroll", list) : throw new ArgumentException(name);

        public Point Center(FrameworkElement part) => part.TranslatePoint(new Point(part.ActualWidth / 2, part.ActualHeight / 2), view);

        public void Put(string name, DateTime moment, bool isTall = false, string category = "")
        {
            var item = new ItemCard
            {
                Id = DocName.NewId(), Name = name, Type = ItemType.Video, Category = category, Size = 5000, At = moment, Added = moment, Created = moment, Seconds = 65, Thumb = 100, Width = isTall ? 1080 : 1920, Height = isTall ? 1920 : 1080,
            };
            device.Engine.Catalog.Change(chat.ChatId, archive => archive.With(item, DocName.Card(DocName.NewId()).ToString()));
        }

        /// <summary>Строки ленты на экране и место каждой.</summary>
        public Dictionary<FeedRow, double> Rows() => Inside<ListBoxItem>(Feed).Where(row => row is { IsVisible: true, DataContext: FeedRow }).Select(row => (Row: (FeedRow)row.DataContext, Top: row.TranslatePoint(default, Feed).Y, row.ActualHeight))
            .Where(row => row.Top + row.ActualHeight > 0 && row.Top < Feed.ViewportHeight).ToDictionary(row => row.Row, row => row.Top);

        /// <summary>На сколько сдвинулись строки, которые видны и теперь.</summary>
        public List<double> Moved(Dictionary<FeedRow, double> before) => [.. Rows().Where(row => before.ContainsKey(row.Key)).Select(row => row.Value - before[row.Key])];

        /// <summary>Крутит колесо над серединой ленты: вверх, а если щелчков меньше нуля, вниз.</summary>
        public Task Wheel(int clicks) => Wheel(Middle, clicks);

        public Task WheelOver(FrameworkElement part, int clicks) => Wheel(Center(part), clicks);

        private async Task Wheel(Point at, int clicks)
        {
            for (var click = 0; click < Math.Abs(clicks); click++)
            {
                var hit = (UIElement)view.InputHitTest(at);
                foreach (var turn in new[] { Mouse.PreviewMouseWheelEvent, Mouse.MouseWheelEvent })
                {
                    var act = new MouseWheelEventArgs(Mouse.PrimaryDevice, Environment.TickCount, Math.Sign(clicks) * Mouse.MouseWheelDeltaForOneLine) { RoutedEvent = turn };
                    hit.RaiseEvent(act);
                    if (act.Handled) break;
                }
                // Следующий щелчок Windows отдаёт, когда окно разобрало срочное после этого, пусть и не успело нарисовать кадр.
                await Dispatcher.Yield(DispatcherPriority.Loaded);
            }
            await Idle();
        }

        /// <summary>Тянет ползунок мышью. Ложь, если под мышью не он.</summary>
        public async Task<bool> Drag(double down)
        {
            if (Under<Thumb>(Center(Slider)) is not { } held) return false;
            held.RaiseEvent(new DragDeltaEventArgs(0, down) { RoutedEvent = Thumb.DragDeltaEvent });
            await Idle();
            return held == Slider;
        }

        /// <summary>Какому списку достанется мышь. У альбома внутри ленты тоже свой список, но без имени.</summary>
        public string? ListUnder(Point at) => Under<ItemsControl>(at, list => list.Name.Length > 0)?.Name;
        public Button? ButtonUnder(Point at) => Under<Button>(at);
        public Button ButtonOf(ItemModel item) => Inside<Button>(Feed).First(button => button.DataContext == item && button.Command is not null);

        private T? Under<T>(Point at, Func<T, bool>? fits = null) where T : DependencyObject
        {
            for (var hit = view.InputHitTest(at) as DependencyObject; hit is not null; hit = VisualTreeHelper.GetParent(hit))
                if (hit is T found && fits?.Invoke(found) != false) return found;
            return null;
        }

        public void Dispose() => window.Close();
    }
}
