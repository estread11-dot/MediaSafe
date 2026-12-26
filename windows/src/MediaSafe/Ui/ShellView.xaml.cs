using System.ComponentModel;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Threading;

namespace MediaSafe.Ui;

public partial class ShellView
{
    private static readonly TimeSpan DayRest = TimeSpan.FromSeconds(1.4);

    /// <summary>Столько точек сверху остаётся над найденным сообщением: там плавает дата.</summary>
    private const double Above = 44;

    private readonly DispatcherTimer resting;
    private ScrollViewer? scroll;

    /// <summary>Лента стоит в самом низу и должна там оставаться, когда приходит новое.</summary>
    private bool isAtBottom = true;

    public ShellView()
    {
        InitializeComponent();
        resting = new DispatcherTimer(DayRest, DispatcherPriority.Background, (_, _) => HideDay(), Dispatcher);
        resting.Stop();
        DataContextChanged += (_, change) =>
        {
            if (change.OldValue is ShellModel old) Leave(old);
            if (change.NewValue is ShellModel model) Follow(model);
        };
        Loaded += (_, _) => FollowScroll();
        Unloaded += (_, _) =>
        {
            resting.Stop();
            if (DataContext is ShellModel model) Leave(model);
        };
    }

    private void Follow(ShellModel model)
    {
        model.PropertyChanged += OnModelChanged;
        model.Feed.Changed += OnFeedChanged;
        model.Feed.Revealed += OnRevealed;
    }

    private void Leave(ShellModel model)
    {
        model.PropertyChanged -= OnModelChanged;
        model.Feed.Changed -= OnFeedChanged;
        model.Feed.Revealed -= OnRevealed;
    }

    private ShellModel Model => (ShellModel)DataContext;

    public void FocusSearch() => SearchField.Focus();

    private void OnModelChanged(object? sender, PropertyChangedEventArgs change)
    {
        if (change.PropertyName == nameof(ShellModel.IsDrawerOpen)) MoveDrawer(Model.IsDrawerOpen);
        // Другая категория показывается с начала, а лента с конца: новое в ней внизу.
        if (change.PropertyName is not (nameof(ShellModel.Place) or nameof(ShellModel.Search) or nameof(ShellModel.Sort) or nameof(ShellModel.View))) return;
        (Items.Template.FindName("Scroll", Items) as ScrollViewer)?.ScrollToTop();
        isAtBottom = true;
        ToBottom();
    }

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
        };
        // Колесо крутят вверх, значит, стоять внизу больше не надо.
        Messages.PreviewMouseWheel += (_, wheel) => isAtBottom &= wheel.Delta < 0;
        ToBottom();
    }

    private void OnFeedChanged()
    {
        if (isAtBottom) ToBottom();
    }

    /// <summary>Высота строк, до которых ещё не докрутили, известна лишь примерно, поэтому до самого низа доходим в несколько шагов.</summary>
    private void ToBottom() => Dispatcher.BeginInvoke(DispatcherPriority.Loaded, () =>
    {
        if (scroll is null || !Messages.IsVisible) return;
        for (var step = 0; step < 6; step++)
        {
            scroll.ScrollToBottom();
            Messages.UpdateLayout();
            if (scroll.VerticalOffset >= scroll.ScrollableHeight - 1) break;
        }
        isAtBottom = true;
    });

    private void OnRevealed(FeedRow row)
    {
        isAtBottom = false;
        // Лента ещё строится: показываем найденное, когда она будет готова.
        Dispatcher.BeginInvoke(DispatcherPriority.Background, () =>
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
                var off = place.TransformToAncestor(scroll).Transform(default).Y - (row is DayRow ? 0 : Above);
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

    /// <summary>Пока ленту крутят, наверху видно, какой это день.</summary>
    private void ShowDay()
    {
        FeedRow? top = null;
        var isOnScreen = false;
        foreach (var (row, y) in Rows())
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
    private IEnumerable<(FeedRow Row, double Y)> Rows()
    {
        if (Panel(Messages) is not { } panel) yield break;
        foreach (UIElement child in panel.Children)
            if (child is ListBoxItem { DataContext: FeedRow row } place && place.IsVisible) yield return (row, place.TransformToAncestor(scroll!).Transform(default).Y);

        static VirtualizingStackPanel? Panel(DependencyObject place)
        {
            for (var i = 0; i < VisualTreeHelper.GetChildrenCount(place); i++)
            {
                var child = VisualTreeHelper.GetChild(place, i);
                if ((child as VirtualizingStackPanel ?? Panel(child)) is { } found) return found;
            }
            return null;
        }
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

    private void OnFeedSize(object sender, SizeChangedEventArgs e) => (DataContext as ShellModel)?.Fit(e.NewSize.Width - 26);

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

    private void OnPick(object sender, RoutedEventArgs e) => Model.TogglePicked(Of<ItemModel>(sender));
    private void OnShowInFeed(object sender, RoutedEventArgs e) => Model.ShowInFeed(Of<ItemModel>(sender));
    private void OnEdit(object sender, RoutedEventArgs e) => Model.Edit(Of<ItemModel>(sender));
    private void OnMove(object sender, RoutedEventArgs e) => Model.MoveOneCommand.Execute(Of<ItemModel>(sender));
    private void OnSave(object sender, RoutedEventArgs e) => Model.Save([Of<ItemModel>(sender)]);
    private void OnDelete(object sender, RoutedEventArgs e) => Model.Delete([Of<ItemModel>(sender)]);
    private void OnAddCategory(object sender, RoutedEventArgs e) => Model.AddCategoryCommand.Execute(Of<PlaceRow>(sender));
    private void OnRemoveGroup(object sender, RoutedEventArgs e) => Model.RemoveGroupCommand.Execute(Of<ArchiveRow>(sender));
    private void OnRenameCategory(object sender, RoutedEventArgs e) => Model.RenameCategoryCommand.Execute(Of<CategoryRow>(sender));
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
