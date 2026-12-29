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

    /// <summary>Окно достроило всё, что собиралось.</summary>
    private static async Task Idle() => await Dispatcher.Yield(DispatcherPriority.ApplicationIdle);

    [Fact]
    public Task The_wheel_turns_the_feed_up_to_the_oldest_item() => OnStage(async stage =>
    {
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

    [Fact]
    public Task The_slider_follows_the_mouse_and_new_files_leave_the_feed_alone() => OnStage(async stage =>
    {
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

        stage.Shell.ToggleGalleryCommand.Execute(null);
        await Idle();
        Assert.Equal(("Items", "Items"), (stage.ListUnder(stage.Middle), stage.ListUnder(stage.Edge)));
        await stage.Wheel(-1);
        Assert.True(stage.Gallery.VerticalOffset > 40, $"галерея сдвинулась на {stage.Gallery.VerticalOffset}");

        stage.Shell.ToggleGalleryCommand.Execute(null);
        await Idle();
        Assert.Equal(("Messages", "Messages"), (stage.ListUnder(stage.Middle), stage.ListUnder(stage.Edge)));
        Assert.Equal(stage.Feed.ScrollableHeight, stage.Feed.VerticalOffset, 1.0);
    });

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
            for (var i = 0; i < 120; i++) Put($"{i}.mp4", DateTime.Today.AddDays(-20 + i / 6).AddHours(10).AddSeconds(i % 6 * 3 + (i % 4 == 0 ? 400 : 0)), isTall: i % 3 == 0);
            Shell = new ShellModel(device.Engine, new Themes(device.Engine.Options, () => false), _ => { }, (_, _) => { });
            Shell.Refresh();
            view = new ShellView { DataContext = Shell };
            window = new Window { Content = view, WindowStartupLocation = WindowStartupLocation.Manual, Left = -20000, Top = -20000, Width = 1146, Height = 793, ShowActivated = false, ShowInTaskbar = false };
            window.Show();
        }

        public ShellModel Shell { get; }
        public ScrollViewer Feed => ScrollOf("Messages");
        public ScrollViewer Gallery => ScrollOf("Items");
        public Thumb Slider => Inside<Thumb>((ScrollBar)Feed.Template.FindName("PART_VerticalScrollBar", Feed)).Single();

        private FrameworkElement Place => (FrameworkElement)view.FindName("Feed");
        public Point Middle => Place.TranslatePoint(new Point(Place.ActualWidth / 2, Place.ActualHeight / 2), view);
        public Point Edge => Place.TranslatePoint(new Point(Place.ActualWidth - 6, Place.ActualHeight / 2), view);

        private ScrollViewer ScrollOf(string name) => view.FindName(name) is ItemsControl list ? (ScrollViewer)list.Template.FindName("Scroll", list) : throw new ArgumentException(name);

        public Point Center(FrameworkElement part) => part.TranslatePoint(new Point(part.ActualWidth / 2, part.ActualHeight / 2), view);

        public void Put(string name, DateTime moment, bool isTall = false)
        {
            var item = new ItemCard
            {
                Id = DocName.NewId(), Name = name, Type = ItemType.Video, Size = 5000, At = moment, Added = moment, Created = moment, Seconds = 65, Thumb = 100, Width = isTall ? 1080 : 1920, Height = isTall ? 1920 : 1080,
            };
            device.Engine.Catalog.Change(chat.ChatId, archive => archive.With(item, DocName.Card(DocName.NewId()).ToString()));
        }

        /// <summary>Строки ленты на экране и место каждой.</summary>
        public Dictionary<FeedRow, double> Rows() => Inside<ListBoxItem>(Feed).Where(row => row is { IsVisible: true, DataContext: FeedRow }).Select(row => (Row: (FeedRow)row.DataContext, Top: row.TranslatePoint(default, Feed).Y, row.ActualHeight))
            .Where(row => row.Top + row.ActualHeight > 0 && row.Top < Feed.ViewportHeight).ToDictionary(row => row.Row, row => row.Top);

        /// <summary>На сколько сдвинулись строки, которые видны и теперь.</summary>
        public List<double> Moved(Dictionary<FeedRow, double> before) => [.. Rows().Where(row => before.ContainsKey(row.Key)).Select(row => row.Value - before[row.Key])];

        /// <summary>Крутит колесо над серединой ленты: вверх, а если щелчков меньше нуля, вниз.</summary>
        public async Task Wheel(int clicks)
        {
            for (var click = 0; click < Math.Abs(clicks); click++)
            {
                var hit = (UIElement)view.InputHitTest(Middle);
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

        private static IEnumerable<T> Inside<T>(DependencyObject at) where T : DependencyObject
        {
            for (var i = 0; i < VisualTreeHelper.GetChildrenCount(at); i++)
            {
                var child = VisualTreeHelper.GetChild(at, i);
                if (child is T found) yield return found;
                foreach (var inner in Inside<T>(child)) yield return inner;
            }
        }

        public void Dispose() => window.Close();
    }
}
