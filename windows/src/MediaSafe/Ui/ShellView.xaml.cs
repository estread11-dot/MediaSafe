using System.ComponentModel;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;

namespace MediaSafe.Ui;

public partial class ShellView
{
    public ShellView()
    {
        InitializeComponent();
        DataContextChanged += (_, change) =>
        {
            if (change.OldValue is ShellModel old) old.PropertyChanged -= OnModelChanged;
            if (change.NewValue is ShellModel model) model.PropertyChanged += OnModelChanged;
        };
        Unloaded += (_, _) =>
        {
            if (DataContext is ShellModel model) model.PropertyChanged -= OnModelChanged;
        };
    }

    private ShellModel Model => (ShellModel)DataContext;

    public void FocusSearch() => SearchField.Focus();

    private void OnModelChanged(object? sender, PropertyChangedEventArgs change)
    {
        if (change.PropertyName == nameof(ShellModel.IsDrawerOpen)) MoveDrawer(Model.IsDrawerOpen);
        // Другая категория показывается с начала.
        if (change.PropertyName is nameof(ShellModel.Place) or nameof(ShellModel.Search) or nameof(ShellModel.Sort) or nameof(ShellModel.ShowAsList)) (Items.Template.FindName("Scroll", Items) as ScrollViewer)?.ScrollToTop();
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
