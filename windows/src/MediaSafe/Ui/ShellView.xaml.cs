using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Threading;
using MediaSafe.Storage;
using MediaSafe.Vault;

namespace MediaSafe.Ui;

public partial class ShellView
{
    private static readonly TimeSpan DayRest = TimeSpan.FromSeconds(1.4);

    /// <summary>Столько точек сверху остаётся над найденным сообщением: там плавает дата.</summary>
    private const double Above = 44;

    private readonly DispatcherTimer resting, looking;
    private ScrollViewer? scroll;

    /// <summary>Лента стоит в самом низу и должна там оставаться, когда приходит новое.</summary>
    private bool isAtBottom = true;

    /// <summary>Лента уже собирается вниз.</summary>
    private bool isGoingDown;

    /// <summary>Что было наверху, пока ленту меняют.</summary>
    private Spot? held;

    /// <summary>Сообщение наверху ленты: где стоит его начало и какая часть уже прокручена. Картинка могла стать меньше, и тогда важно именно это.</summary>
    private sealed record Spot(FeedRow Row, double Y, double Height)
    {
        public double At(double height) => Y < 0 && Height > 0 ? Y / Height * height : Y;
    }

    public ShellView()
    {
        InitializeComponent();
        resting = new DispatcherTimer(DayRest, DispatcherPriority.Background, (_, _) => HideDay(), Dispatcher);
        resting.Stop();
        // Пока ленту крутят, видео в ней не заводятся: иначе каждое мелькнувшее начинало бы скачиваться.
        looking = new DispatcherTimer(TimeSpan.FromMilliseconds(260), DispatcherPriority.Background, (_, _) => LookAtVideos(), Dispatcher);
        DataContextChanged += (_, change) =>
        {
            if (change.OldValue is ShellModel old) Leave(old);
            if (change.NewValue is ShellModel model) Follow(model);
        };
        Loaded += (_, _) => FollowScroll();
        Unloaded += (_, _) =>
        {
            resting.Stop();
            looking.Stop();
            if (DataContext is ShellModel model) Leave(model);
        };
    }

    private void Follow(ShellModel model)
    {
        model.PropertyChanged += OnModelChanged;
        model.Feed.Changing += OnFeedChanging;
        model.Feed.Changed += OnFeedChanged;
        model.Feed.Revealed += OnRevealed;
        model.Gallery.PropertyChanged += OnGalleryChanged;
        model.Sent += OnSent;
        model.FitGallery(InfoSide.Width - 1);
    }

    private void Leave(ShellModel model)
    {
        model.PropertyChanged -= OnModelChanged;
        model.Feed.Changing -= OnFeedChanging;
        model.Feed.Changed -= OnFeedChanged;
        model.Feed.Revealed -= OnRevealed;
        model.Gallery.PropertyChanged -= OnGalleryChanged;
        model.Sent -= OnSent;
    }

    private ShellModel Model => (ShellModel)DataContext;

    public void FocusSearch() => SearchField.Focus();

    /// <summary>Начали печатать, не выбрав поле: буквы попадают в сообщение, как в Telegram.</summary>
    public bool Type(string text)
    {
        // Пробел нажимает выбранную с клавиатуры кнопку, и в сообщении ему делать нечего.
        if (!Model.CanAttach || Model.IsPicking || text.Length == 0 || char.IsControl(text[0]) || char.IsWhiteSpace(text[0])) return false;
        Letter.Focus();
        Letter.CaretIndex = Letter.Text.Length;
        Letter.SelectedText = text;
        Letter.CaretIndex = Letter.Text.Length;
        return true;
    }

    /// <summary>Открыли группу или категорию мышью: можно сразу писать.</summary>
    private void OnPlaceUp(object sender, MouseButtonEventArgs e) => Dispatcher.BeginInvoke(DispatcherPriority.Input, () => Letter.Focus());

    private void OnModelChanged(object? sender, PropertyChangedEventArgs change)
    {
        if (change.PropertyName == nameof(ShellModel.IsDrawerOpen)) MoveDrawer(Model.IsDrawerOpen);
        if (change.PropertyName is nameof(ShellModel.Videos) or nameof(ShellModel.IsFeed)) LookSoon();
        // Найденное и галерея показываются с начала, а лента с конца: новое в ней внизу.
        if (change.PropertyName is nameof(ShellModel.Place) or nameof(ShellModel.Sort) or nameof(ShellModel.GalleryAsList)) ToTop(Shelf);
        if (change.PropertyName is not (nameof(ShellModel.Place) or nameof(ShellModel.Section) or nameof(ShellModel.GroupsPictures) or nameof(ShellModel.Search))) return;
        ToTop(Items);
        isAtBottom = true;
        ToBottom();
    }

    private void OnGalleryChanged(object? sender, PropertyChangedEventArgs change)
    {
        if (change.PropertyName == nameof(GalleryModel.Kind)) ToTop(Shelf);
    }

    /// <summary>Строки сменятся чуть позже, и список, который их ещё не видел, наверху бы не удержался.</summary>
    private void ToTop(ItemsControl list) => Dispatcher.BeginInvoke(DispatcherPriority.Loaded, () => ScrollOf(list)?.ScrollToTop());

    private static ScrollViewer? ScrollOf(ItemsControl list) => list.Template?.FindName("Scroll", list) as ScrollViewer;

    private void FollowScroll()
    {
        if (scroll is not null || Messages.Template.FindName("Scroll", Messages) is not ScrollViewer found) return;
        scroll = found;
        scroll.ScrollChanged += (_, change) =>
        {
            // Размер ленты меняется и сам: пока она строится и когда приходит новое. Это не человек её прокрутил.
            if (change is { ExtentHeightChange: 0, ViewportHeightChange: 0 }) isAtBottom = scroll.VerticalOffset >= scroll.ScrollableHeight - 4;
            else if (isAtBottom && change.ViewportHeightChange != 0) ToBottom();
            Down.Visibility = scroll.ScrollableHeight - scroll.VerticalOffset > 500 ? Visibility.Visible : Visibility.Collapsed;
            if (change.VerticalChange != 0) ShowDay();
            LookSoon();
        };
        // Ползунок тянут сами: стоять ли ленте внизу, решает место, где его оставили.
        Messages.AddHandler(ScrollBar.ScrollEvent, new ScrollEventHandler((_, moved) => isAtBottom = moved.NewValue >= ((ScrollBar)moved.OriginalSource).Maximum - 4));
        ToBottom();
    }

    private void OnWheel(object sender, MouseWheelEventArgs e)
    {
        // Колесо крутят вверх, значит, стоять внизу больше не надо.
        isAtBottom &= e.Delta < 0;
        Turn(Model.IsFeed ? scroll : ScrollOf(Items), e);
    }

    private void OnShelfWheel(object sender, MouseWheelEventArgs e) => Turn(ScrollOf(Shelf), e);

    /// <summary>Сообщения и плитки высокие, поэтому колесо листает их крупнее, чем обычный список: щелчок сдвигает на 120 точек, а не на 48.</summary>
    private static void Turn(ScrollViewer? place, MouseWheelEventArgs e)
    {
        if (place is null) return;
        var click = SystemParameters.WheelScrollLines is >= 0 and var lines ? lines * 40 : place.ViewportHeight;
        place.ScrollToVerticalOffset(place.VerticalOffset - click * e.Delta / Mouse.MouseWheelDeltaForOneLine);
        // Быстрое колесо щёлкает по нескольку раз за кадр. Без этого следующий щелчок считал бы от старого места и пропадал.
        place.UpdateLayout();
        e.Handled = true;
    }

    private void OnFeedChanging() => held = isAtBottom || scroll is null ? null : Top();

    private void OnFeedChanged(bool replaced)
    {
        if (isAtBottom) ToBottom();
        // Пришло сразу много, например прочитался каталог: то, на что смотрят, должно остаться на месте.
        else if (replaced && held is not null && Model.Feed.Rows.Contains(held.Row)) Bring(held.Row, held.At, DispatcherPriority.Loaded);
        held = null;
        LookSoon();
    }

    /// <summary>Сообщение, которое сейчас наверху, и где стоит его начало.</summary>
    private Spot? Top() => Rows().LastOrDefault(spot => spot.Y <= Above);

    /// <summary>Высота строк, до которых ещё не докрутили, известна лишь примерно, поэтому до самого низа доходим в несколько шагов.</summary>
    private void ToBottom()
    {
        // Попросить об этом могут сразу несколько перемен подряд, а в длинной ленте каждый такой проход стоит долей секунды.
        if (isGoingDown) return;
        isGoingDown = true;
        Dispatcher.BeginInvoke(DispatcherPriority.Loaded, () =>
        {
            isGoingDown = false;
            if (scroll is null || !Messages.IsVisible) return;
            for (var step = 0; step < 6; step++)
            {
                scroll.ScrollToBottom();
                Messages.UpdateLayout();
                if (scroll.VerticalOffset >= scroll.ScrollableHeight - 1) break;
            }
            isAtBottom = true;
        });
    }

    private void OnRevealed(FeedRow row) => Bring(row, _ => row is DayRow ? 0 : Above, DispatcherPriority.Background);

    /// <summary>Ставит строку на нужное место от верха ленты.</summary>
    /// <param name="row">Какую.</param>
    /// <param name="to">Куда, если высота у неё такая.</param>
    /// <param name="when">Когда лента будет готова.</param>
    private void Bring(FeedRow row, Func<double, double> to, DispatcherPriority when)
    {
        isAtBottom = false;
        // Лента ещё строится: показываем найденное, когда она будет готова.
        Dispatcher.BeginInvoke(when, () =>
        {
            if (scroll is null) return;
            for (var step = 0; step < 12; step++)
            {
                Messages.UpdateLayout();
                if (Messages.ItemContainerGenerator.ContainerFromItem(row) is not FrameworkElement place || !place.IsVisible)
                {
                    Messages.ScrollIntoView(row);
                    continue;
                }
                var off = place.TransformToAncestor(scroll).Transform(default).Y - to(place.ActualHeight);
                if (Math.Abs(off) < 2) break;
                var before = scroll.VerticalOffset;
                scroll.ScrollToVerticalOffset(before + off);
                Messages.UpdateLayout();
                if (Math.Abs(scroll.VerticalOffset - before) < 1) break;
            }
            isAtBottom = scroll.VerticalOffset >= scroll.ScrollableHeight - 4;
        });
    }

    private void OnDown(object sender, RoutedEventArgs e) => ToBottom();

    /// <summary>Своё сообщение видно сразу, даже если ленту до этого прокрутили вверх.</summary>
    private void OnSent()
    {
        isAtBottom = true;
        ToBottom();
    }

    /// <summary>Enter отправляет, а с Shift начинает новую строку, как в Telegram.</summary>
    private void OnLetterKey(object sender, KeyEventArgs e)
    {
        if (e.Key != Key.Enter || Keyboard.Modifiers != ModifierKeys.None) return;
        Model.SendCommand.Execute(null);
        e.Handled = true;
    }

    /// <summary>Открывает панель смайликов самой Windows, ту же, что по Win и точке.</summary>
    private void OnEmoji(object sender, RoutedEventArgs e)
    {
        const byte windows = 0x5B, dot = 0xBE;
        const uint up = 2;
        Letter.Focus();
        PressKey(windows, 0, 0, 0);
        PressKey(dot, 0, 0, 0);
        PressKey(dot, 0, up, 0);
        PressKey(windows, 0, up, 0);
    }

    [LibraryImport("user32", EntryPoint = "keybd_event")]
    private static partial void PressKey(byte key, byte scan, uint flags, nuint extra);

    private void OnFind(object sender, RoutedEventArgs e) => FocusSearch();

    /// <summary>В узком окне сведения ложатся поверх ленты, а в широком стоят рядом с ней. Ширина у них та же, что в Telegram.</summary>
    private void OnSize(object sender, SizeChangedEventArgs e)
    {
        Grid.SetColumn(InfoSide, IsNarrow(e.NewSize.Width) ? 2 : 3);
        InfoSide.Width = e.NewSize.Width < 1240 ? 345 : 392;
        (DataContext as ShellModel)?.FitGallery(InfoSide.Width - 1);
    }

    private static bool IsNarrow(double width) => width < 1060;

    private void LookSoon()
    {
        looking.Stop();
        looking.Start();
    }

    /// <summary>Отдаёт модели видео, которые видны хотя бы наполовину: они начнут играть прямо в ленте.</summary>
    private void LookAtVideos()
    {
        looking.Stop();
        if (DataContext is not ShellModel model || scroll is null) return;
        var middle = scroll.ViewportHeight / 2;
        var visible = new List<(ItemModel Item, double Off)>();
        if (model.IsFeed && Panel(Messages) is { } panel)
            foreach (var place in Within<VideoPicture>(panel))
            {
                if (place is not { DataContext: ItemModel { Card.Type: ItemType.Video } item, IsVisible: true, ActualHeight: > 0 }) continue;
                var top = place.TransformToAncestor(scroll).Transform(default).Y;
                var seen = Math.Min(top + place.ActualHeight, scroll.ViewportHeight) - Math.Max(top, 0);
                if (seen >= place.ActualHeight / 2) visible.Add((item, Math.Abs(top + place.ActualHeight / 2 - middle)));
            }
        model.Videos.Show([.. visible.OrderBy(video => video.Off).Select(video => video.Item)]);
    }

    private static IEnumerable<T> Within<T>(DependencyObject place) where T : DependencyObject
    {
        for (var i = 0; i < VisualTreeHelper.GetChildrenCount(place); i++)
        {
            var child = VisualTreeHelper.GetChild(place, i);
            if (child is T found) yield return found;
            else foreach (var inner in Within<T>(child)) yield return inner;
        }
    }

    private static VirtualizingStackPanel? Panel(DependencyObject place) => Within<VirtualizingStackPanel>(place).FirstOrDefault();

    /// <summary>Пока ленту крутят, наверху видно, какой это день.</summary>
    private void ShowDay()
    {
        FeedRow? top = null;
        var isOnScreen = false;
        foreach (var (row, y, _) in Rows())
        {
            if (y <= 8) top = row;
            // Настоящая дата уже стоит на этом месте, второй над ней не нужно.
            else if (row is DayRow && y < 40) isOnScreen = true;
        }
        if (top is null || isOnScreen || scroll!.ScrollableHeight < 1)
        {
            HideDay();
            return;
        }
        Floating.Content = Words.Day(top.Day, DateTime.Today);
        Floating.Tag = top.Day;
        if (!Floating.IsHitTestVisible) Floating.BeginAnimation(OpacityProperty, new DoubleAnimation(1, TimeSpan.FromMilliseconds(120)));
        Floating.IsHitTestVisible = true;
        resting.Stop();
        resting.Start();
    }

    private void HideDay()
    {
        resting.Stop();
        if (!Floating.IsHitTestVisible || Floating.IsMouseOver) return;
        Floating.IsHitTestVisible = false;
        Floating.BeginAnimation(OpacityProperty, new DoubleAnimation(0, TimeSpan.FromMilliseconds(260)));
    }

    /// <summary>Строки ленты, которые сейчас построены, и где они стоят.</summary>
    private IEnumerable<Spot> Rows()
    {
        if (Panel(Messages) is not { } panel) yield break;
        foreach (UIElement child in panel.Children)
            if (child is ListBoxItem { DataContext: FeedRow row } place && place.IsVisible) yield return new Spot(row, place.TransformToAncestor(scroll!).Transform(default).Y, place.ActualHeight);
    }

    private void OnFloatingDay(object sender, RoutedEventArgs e)
    {
        if (Floating.Tag is DateTime day) Model.OpenCalendarCommand.Execute(new DayRow { Day = day });
    }

    private void MoveDrawer(bool open)
    {
        var time = TimeSpan.FromMilliseconds(170);
        var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
        if (open) DrawerLayer.Visibility = Visibility.Visible;
        var slide = new DoubleAnimation(open ? 0 : -Drawer.Width, time) { EasingFunction = ease };
        if (!open) slide.Completed += (_, _) =>
        {
            if (DataContext is ShellModel { IsDrawerOpen: false }) DrawerLayer.Visibility = Visibility.Collapsed;
        };
        ((TranslateTransform)Drawer.RenderTransform).BeginAnimation(TranslateTransform.XProperty, slide);
        DrawerVeil.BeginAnimation(OpacityProperty, new DoubleAnimation(open ? 1 : 0, time));
    }

    private void OnDrawerVeil(object sender, MouseButtonEventArgs e) => Model.IsDrawerOpen = false;

    /// <summary>
    /// При другой ширине картинки другого размера. На экране должно остаться то сообщение, которое на нём и было: сведения
    /// справа открывают не для того, чтобы потом искать своё место заново.
    /// </summary>
    private void OnFeedSize(object sender, SizeChangedEventArgs e)
    {
        if (DataContext is not ShellModel model) return;
        var seen = scroll is null || isAtBottom || !e.WidthChanged ? null : Top();
        model.Fit(e.NewSize.Width - 26);
        if (seen is not null) Bring(seen.Row, seen.At, DispatcherPriority.Loaded);
        else if (isAtBottom && e.WidthChanged) ToBottom();
    }

    /// <summary>Меню кнопки открывается и левой кнопкой мыши, сразу под ней.</summary>
    private void OnMenu(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { ContextMenu: { } menu } button) return;
        (menu.PlacementTarget, menu.Placement) = (button, PlacementMode.Bottom);
        menu.IsOpen = true;
    }

    /// <summary>Ctrl и нажатие выбирают материал, как в Проводнике.</summary>
    private void OnItemDown(object sender, MouseButtonEventArgs e)
    {
        if (Keyboard.Modifiers != ModifierKeys.Control || sender is not FrameworkElement { DataContext: ItemModel item }) return;
        Model.TogglePicked(item);
        e.Handled = true;
    }

    private static T Of<T>(object sender) => (T)((FrameworkElement)sender).DataContext;

    private void OnCopy(object sender, RoutedEventArgs e) => Model.Copy(Of<ItemModel>(sender));

    /// <summary>Пока что-то выбрано, нажатие на сообщение тоже выбирает.</summary>
    private void OnNoteUp(object sender, MouseButtonEventArgs e)
    {
        if (Model.IsPicking) Model.TogglePicked(Of<ItemModel>(sender));
    }

    private void OnOpenTelegram(object sender, RoutedEventArgs e) => Model.OpenTelegramCommand.Execute(Of<PlaceRow>(sender));
    private void OnPick(object sender, RoutedEventArgs e) => Model.TogglePicked(Of<ItemModel>(sender));
    private void OnShowInFeed(object sender, RoutedEventArgs e)
    {
        Model.ShowInFeed(Of<ItemModel>(sender));
        // В узком окне сведения закрывали бы как раз то, что просили показать.
        if (IsNarrow(ActualWidth)) Model.ShowsInfo = false;
    }
    private void OnEdit(object sender, RoutedEventArgs e) => Model.Edit(Of<ItemModel>(sender));
    private void OnMove(object sender, RoutedEventArgs e) => Model.MoveOneCommand.Execute(Of<ItemModel>(sender));
    private void OnSave(object sender, RoutedEventArgs e) => Model.Save([Of<ItemModel>(sender)]);
    private void OnDelete(object sender, RoutedEventArgs e) => Model.Delete([Of<ItemModel>(sender)]);
    private void OnLink(object sender, RoutedEventArgs e) => Links.Site(Of<LinkRow>(sender).Url);
    private void OnCopyLink(object sender, RoutedEventArgs e) => Model.Copy(Of<LinkRow>(sender).Url, "Ссылка скопирована.");

    private void OnShowLink(object sender, RoutedEventArgs e)
    {
        Model.ShowInFeed(Of<LinkRow>(sender).Item);
        if (IsNarrow(ActualWidth)) Model.ShowsInfo = false;
    }

    private void OnTrust(object sender, RoutedEventArgs e) => Model.Trust(Of<ItemModel>(sender));
    private void OnDistrust(object sender, RoutedEventArgs e) => Model.Distrust(Of<ItemModel>(sender)).Watch("Открытое видео");
    private void OnShowOpened(object sender, RoutedEventArgs e) => Model.ShowOpened(Of<ItemModel>(sender));
    private void OnTrustAll(object sender, RoutedEventArgs e) => Model.TrustAllCommand.Execute(Of<PlaceRow>(sender));
    private void OnEraseOpened(object sender, RoutedEventArgs e) => Model.EraseOpenedCommand.Execute(Of<PlaceRow>(sender));
    private void OnAddCategory(object sender, RoutedEventArgs e) => Model.AddCategoryCommand.Execute(Of<PlaceRow>(sender));
    private void OnOpenFolder(object sender, RoutedEventArgs e) => Model.OpenFolderCommand.Execute(Of<PlaceRow>(sender));
    private void OnRemoveGroup(object sender, RoutedEventArgs e) => Model.RemoveGroupCommand.Execute(Of<ArchiveRow>(sender));
    private void OnRenameCategory(object sender, RoutedEventArgs e) => Model.ChangeCategoryCommand.Execute(Of<CategoryRow>(sender));
    private void OnRemoveCategory(object sender, RoutedEventArgs e) => Model.RemoveCategoryCommand.Execute(Of<CategoryRow>(sender));

    // Перетаскивание файлов. Мы их только читаем, поэтому отправителю всегда отвечаем «копия».

    private static bool HasFiles(DragEventArgs e) => e.Data.GetDataPresent(DataFormats.FileDrop) && e.AllowedEffects.HasFlag(DragDropEffects.Copy);

    private void OnDragEnter(object sender, DragEventArgs e)
    {
        if (HasFiles(e) && Model.CanAttach) DropHint.Visibility = Visibility.Visible;
        OnDragOver(sender, e);
    }

    private void OnDragOver(object sender, DragEventArgs e)
    {
        e.Effects = HasFiles(e) && Model.CanAttach ? DragDropEffects.Copy : DragDropEffects.None;
        e.Handled = true;
    }

    private void OnDragLeave(object sender, DragEventArgs e)
    {
        // Уход на вложенный элемент — это ещё не уход из окна.
        var place = e.GetPosition(Feed);
        if (place.X <= 0 || place.Y <= 0 || place.X >= Feed.ActualWidth || place.Y >= Feed.ActualHeight) DropHint.Visibility = Visibility.Collapsed;
    }

    private void OnDrop(object sender, DragEventArgs e)
    {
        DropHint.Visibility = Visibility.Collapsed;
        e.Handled = true;
        if (HasFiles(e) && Model.CanAttach) Take(e, null);
    }

    private void OnPlaceDragOver(object sender, DragEventArgs e)
    {
        e.Effects = HasFiles(e) && RowUnder(e) is ArchiveRow or CategoryRow ? DragDropEffects.Copy : DragDropEffects.None;
        e.Handled = true;
    }

    private void OnPlaceDrop(object sender, DragEventArgs e)
    {
        e.Handled = true;
        if (HasFiles(e) && RowUnder(e) is (ArchiveRow or CategoryRow) and var row) Take(e, row);
    }

    private static PlaceRow? RowUnder(DragEventArgs e) => (e.OriginalSource as FrameworkElement)?.DataContext as PlaceRow;

    private void Take(DragEventArgs e, PlaceRow? to)
    {
        e.Effects = DragDropEffects.Copy;
        if (e.Data.GetData(DataFormats.FileDrop) is not string[] files) return;
        // Проводник ждёт ответа, поэтому окошко откроем, когда он освободится.
        Dispatcher.BeginInvoke(() => Model.Accept(files, to));
        Window.GetWindow(this)?.Activate();
    }
}
