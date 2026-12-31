using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Threading;
using MediaSafe.Storage;

namespace MediaSafe.Ui;

public partial class MainWindow
{
    private readonly AppModel model;
    private readonly Themes themes;
    private readonly OptionsStore options;
    private readonly bool hideSecrets;
    private readonly DispatcherTimer waking;
    private WindowState before;
    private double zoom;
    private bool isFull;

    /// <param name="model">Содержимое окна.</param>
    /// <param name="themes">Светлая или тёмная тема.</param>
    /// <param name="options">Настройки.</param>
    /// <param name="hideSecrets">Не давать снимать экран, пока на нём ключи, код или пароль.</param>
    public MainWindow(AppModel model, Themes themes, OptionsStore options, bool hideSecrets)
    {
        (this.model, this.themes, this.options, this.hideSecrets) = (model, themes, options, hideSecrets);
        DataContext = model;
        InitializeComponent();
        SetZoom();
        model.PropertyChanged += OnModelChanged;
        model.Attention += OnAttention;
        SourceInitialized += (_, _) =>
        {
            PaintTitleBar();
            GuardSecrets();
        };
        themes.Changed += () => Dispatcher.BeginInvoke(DispatcherPriority.Background, PaintTitleBar);
        options.Changed += _ => Dispatcher.BeginInvoke(() =>
        {
            GuardSecrets();
            SetZoom();
        });
        // Длинные окошки прокручиваются внутри себя, а заголовок и кнопки остаются на виду.
        SizeChanged += (_, _) => Resources["BoxHeight"] = Math.Clamp(((FrameworkElement)Content).ActualHeight - 40, 240, 700);
        IsVisibleChanged += (_, _) => Watch();
        StateChanged += (_, _) => Watch();
        PreviewKeyDown += (_, e) =>
        {
            model.Touch();
            e.Handled = OnKey(e.Key == Key.System ? e.SystemKey : e.Key);
        };
        PreviewTextInput += (_, e) => e.Handled = model is { Dialog: null, Shell: { Viewer: null } } && Keyboard.FocusedElement is not (TextBoxBase or PasswordBox) && Find<ShellView>(Screen)?.Type(e.Text) == true;
        PreviewMouseMove += (_, _) => model.Touch();
        PreviewMouseDown += (_, _) => model.Touch();
        PreviewMouseWheel += (_, _) => model.Touch();
        waking = new DispatcherTimer(TimeSpan.FromSeconds(20), DispatcherPriority.Background, (_, _) => KeepAwake(), Dispatcher);
        waking.Start();
    }

    private bool OnKey(Key key)
    {
        if (model.Dialog is { } dialog)
        {
            if (key != Key.Escape) return false;
            // Начатое дело надо дождаться. Сохранение копии закрытием окошка прерывается само.
            if (!dialog.IsBusy && !dialog.StepBack()) dialog.Close();
            return true;
        }
        if (model.Shell is not { } shell) return false;
        if (shell.Viewer is not null) return Find<ViewerView>(Viewer)?.OnKey(key) == true;
        switch (key)
        {
            case Key.L when Keyboard.Modifiers == ModifierKeys.Control:
                shell.LockCommand.Execute(null);
                return true;
            case Key.F when Keyboard.Modifiers == ModifierKeys.Control:
                Find<ShellView>(Screen)?.FocusSearch();
                return true;
            case Key.V when Keyboard.Modifiers == ModifierKeys.Control && Clipboard.ContainsFileDropList():
                shell.Accept([.. Clipboard.GetFileDropList().Cast<string>()]);
                return true;
            case Key.Escape when shell.IsDrawerOpen:
                shell.IsDrawerOpen = false;
                return true;
            case Key.Escape when shell.IsPicking:
                shell.ClearPicked();
                return true;
            case Key.Escape when shell.IsSearching:
                shell.Search = "";
                return true;
            case Key.Escape when shell.Gallery.IsOpen:
                shell.CloseGallery();
                return true;
            default:
                return false;
        }
    }

    private static T? Find<T>(DependencyObject place) where T : DependencyObject
    {
        for (var i = 0; i < VisualTreeHelper.GetChildrenCount(place); i++)
        {
            var child = VisualTreeHelper.GetChild(place, i);
            if ((child as T ?? Find<T>(child)) is { } found) return found;
        }
        return null;
    }

    /// <summary>Показывает окно, даже если оно свёрнуто.</summary>
    public void Reveal()
    {
        Show();
        if (WindowState == WindowState.Minimized) WindowState = WindowState.Normal;
        Activate();
    }

    private void Watch() => model.IsWatched = IsVisible && WindowState != WindowState.Minimized;

    private void OnModelChanged(object? sender, PropertyChangedEventArgs change)
    {
        if (change.PropertyName == nameof(AppModel.Dialog)) OnDialogChanged();
        if (change.PropertyName == nameof(AppModel.Screen)) OnScreenChanged();
        if (change.PropertyName is nameof(AppModel.Dialog) or nameof(AppModel.Screen)) GuardSecrets();
    }

    private void OnScreenChanged()
    {
        switch (model.Screen)
        {
            case SetupModel setup:
                setup.PropertyChanged += (_, change) =>
                {
                    if (change.PropertyName == nameof(SetupModel.HasSecrets)) GuardSecrets();
                };
                break;
            case ShellModel shell:
                shell.PropertyChanged += (_, change) =>
                {
                    if (change.PropertyName != nameof(ShellModel.Viewer)) return;
                    if (shell.Viewer is null) SetFull(false);
                    else shell.Viewer.PropertyChanged += (_, inner) =>
                    {
                        if (inner.PropertyName == nameof(ViewerModel.IsFull) && shell.Viewer is { } viewer) SetFull(viewer.IsFull);
                    };
                };
                break;
        }
    }

    /// <summary>Просмотр во весь экран: без заголовка окна и панели задач.</summary>
    private void SetFull(bool full)
    {
        if (isFull == full) return;
        isFull = full;
        if (full)
        {
            before = WindowState;
            // Уже развёрнутое окно само поверх панели задач не ляжет, его надо сперва свернуть до обычного.
            WindowState = WindowState.Normal;
            (WindowStyle, ResizeMode) = (WindowStyle.None, ResizeMode.NoResize);
            WindowState = WindowState.Maximized;
        }
        else
        {
            (WindowStyle, ResizeMode) = (WindowStyle.SingleBorderWindow, ResizeMode.CanResize);
            WindowState = before;
            PaintTitleBar();
        }
    }

    private void OnDialogChanged()
    {
        if (model.Dialog is null)
        {
            Veil.Visibility = Visibility.Collapsed;
            return;
        }
        if (Veil.Visibility != Visibility.Visible) Veil.BeginAnimation(OpacityProperty, new DoubleAnimation(0, 1, TimeSpan.FromMilliseconds(140)));
        Veil.Visibility = Visibility.Visible;
        // Поле ввода появится чуть позже самого окошка, тогда в него и ставим курсор.
        Dispatcher.BeginInvoke(DispatcherPriority.Input, () => Box.MoveFocus(new TraversalRequest(FocusNavigationDirection.First)));
    }

    /// <summary>Нажатие мимо окошка закрывает его, как в Telegram. Но если там уже что-то набрали, это было бы обидно.</summary>
    private void OnVeilClick(object sender, MouseButtonEventArgs e)
    {
        if (e.OriginalSource == Veil && model.Dialog is { IsBusy: false } dialog and (NoteModel or QuestionModel or OptionsModel or PrivacyModel or MoveModel or CalendarModel or PaperGalleryModel or InsuranceModel or FoldersModel)) dialog.Close();
    }

    /// <summary>
    /// Масштаб из настроек, как «Масштаб» в Telegram Desktop. Увеличивается всё окно целиком, а меню и подсказки берут
    /// тот же масштаб сами.
    /// </summary>
    private void SetZoom()
    {
        var next = Math.Clamp(options.Current.Scale is > 0 and var percent ? percent : OptionsModel.Usual, OptionsModel.Smallest, OptionsModel.Largest) / 100.0;
        if (next == zoom) return;
        zoom = next;
        var transform = new ScaleTransform(zoom, zoom);
        transform.Freeze();
        Whole.LayoutTransform = transform;
        Zoom.Now.Transform = transform;
        // Буквы, подогнанные под точки экрана, при увеличении расплываются.
        TextOptions.SetTextFormattingMode(this, zoom == 1 ? TextFormattingMode.Display : TextFormattingMode.Ideal);
        (MinWidth, MinHeight) = (Math.Min(800 * zoom, SystemParameters.WorkArea.Width), Math.Min(540 * zoom, SystemParameters.WorkArea.Height));
    }

    /// <summary>Пока окно не на виду, о новостях говорит значок на панели задач: он мигает, пока окно не откроют.</summary>
    private void OnAttention(bool aloud)
    {
        const uint tray = 2, untilForeground = 12;
        if (IsActive) return;
        var flash = new Flash { Size = Marshal.SizeOf<Flash>(), Window = new WindowInteropHelper(this).Handle, What = tray | untilForeground, Count = 3 };
        FlashWindowEx(flash);
        if (aloud) System.Media.SystemSounds.Asterisk.Play();
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct Flash
    {
        public int Size;
        public nint Window;
        public uint What, Count, Pause;
    }

    /// <summary>
    /// Делает заголовок окна того же цвета, что и всё остальное, а название в нём прячет: в Telegram Desktop его тоже нет.
    /// На панели задач оно остаётся. Работает в Windows 11.
    /// </summary>
    private void PaintTitleBar()
    {
        const int darkMode = 20, captionColor = 35, textColor = 36, frame = 1;
        const uint noCaption = 1, noIcon = 2;
        var handle = new WindowInteropHelper(this).Handle;
        if (handle == 0) return;
        DwmSetWindowAttribute(handle, darkMode, themes.IsDark ? 1 : 0, sizeof(int));
        DwmSetWindowAttribute(handle, captionColor, ColorOf("Panel"), sizeof(int));
        SetWindowThemeAttribute(handle, frame, new FrameLook { Flags = noCaption | noIcon, Mask = noCaption | noIcon }, Marshal.SizeOf<FrameLook>());
        DwmSetWindowAttribute(handle, textColor, ColorOf("Ink"), sizeof(int));

        // Windows ждёт цвет задом наперёд: синий, зелёный, красный.
        int ColorOf(string name) => FindResource(name) is SolidColorBrush { Color: var color } ? color.B << 16 | color.G << 8 | color.R : 0;
    }

    /// <summary>Пока на экране ключи, код или пароль, снимок окна получится пустым. А по желанию пользователя — всегда.</summary>
    private void GuardSecrets()
    {
        const uint visible = 0, excluded = 0x11;
        var handle = new WindowInteropHelper(this).Handle;
        if (handle != 0) SetWindowDisplayAffinity(handle, hideSecrets && (model.HasSecrets || options.Current.HideOnShots) ? excluded : visible);
    }

    /// <summary>Пока идёт видео, экран не гаснет.</summary>
    private void KeepAwake()
    {
        const uint display = 2, system = 1;
        if (model.Shell?.Viewer?.Player is { KeepsAwake: true }) SetThreadExecutionState(display | system);
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct FrameLook
    {
        public uint Flags, Mask;
    }

    [LibraryImport("uxtheme")]
    private static partial int SetWindowThemeAttribute(nint window, int attribute, in FrameLook look, int size);

    [LibraryImport("user32")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static partial bool FlashWindowEx(in Flash flash);

    [LibraryImport("dwmapi")]
    private static partial int DwmSetWindowAttribute(nint window, int attribute, in int value, int size);

    [LibraryImport("user32")]
    private static partial int SetWindowDisplayAffinity(nint window, uint affinity);

    [LibraryImport("kernel32")]
    private static partial uint SetThreadExecutionState(uint flags);
}
