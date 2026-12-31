using System.Globalization;
using System.Windows;
using System.Windows.Markup;
using MediaSafe.Media;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Ui;
using Microsoft.Win32;

namespace MediaSafe;

/// <summary>Чем запуск отличается от обычного. Учебный режим подставляет сюда поддельный Telegram.</summary>
public sealed record Launch
{
    public AppPaths Paths { get; init; } = AppPaths.Default;
    public Func<ITdTransport> Telegram { get; init; } = () => new TdLibrary();

    /// <summary>Запрещать снимки экрана с ключами и паролем.</summary>
    public bool HideSecrets { get; init; } = true;

    /// <summary>Откуда узнавать о новых версиях. Null — с настоящей страницы выпусков.</summary>
    public Func<OptionsStore, Work.Updates>? Updates { get; init; }

    /// <summary>Подготовить окно до показа: учебный режим может поставить его в нужное место.</summary>
    public Action<Window> Prepare { get; init; } = _ => { };
}

public partial class App
{
    private readonly Launch launch;
    private readonly TimeProvider time = TimeProvider.System;
    private Engine engine = null!;
    private Themes themes = null!;
    private AppModel model = null!;
    private MainWindow? window;
    private bool leaving;

    public App(Launch launch)
    {
        this.launch = launch;
        InitializeComponent();
        var russian = CultureInfo.GetCultureInfo("ru-RU");
        (CultureInfo.DefaultThreadCurrentCulture, CultureInfo.DefaultThreadCurrentUICulture) = (russian, russian);
        (CultureInfo.CurrentCulture, CultureInfo.CurrentUICulture) = (russian, russian);
        FrameworkElement.LanguageProperty.OverrideMetadata(typeof(FrameworkElement), new FrameworkPropertyMetadata(XmlLanguage.GetLanguage("ru-RU")));

        DispatcherUnhandledException += (_, e) =>
        {
            ErrorLog.Write("Окно", e.Exception);
            e.Handled = true;
            // Сбой в окне не должен останавливать отправку. Но если окна ещё нет, прятать беду нельзя.
            if (window is null) Fail(e.Exception);
        };
        AppDomain.CurrentDomain.UnhandledException += (_, e) => ErrorLog.Write("Программа", e.ExceptionObject as Exception ?? new InvalidOperationException());
        SessionEnding += (_, _) => Task.Run(engine.Stop).Wait(TimeSpan.FromSeconds(4));
    }

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
        engine = new Engine(launch.Paths, launch.Telegram(), new MediaProbe(() => engine.Options.Current.VideoThumbs), new WindowsCipher(), time, updates: launch.Updates);
        engine.Updates.Launched += () => Dispatcher.BeginInvoke(() =>
        {
            // Программа сейчас же откроется снова, поэтому об открытых видео не спрашивает: они остаются как есть.
            engine.Trusted.Leave();
            LeaveNow();
        });
        engine.Start();
        themes = new Themes(engine.Options);
        PutOnTheme();
        themes.Changed += () => Dispatcher.BeginInvoke(PutOnTheme);
        model = new AppModel(engine, themes, time);
        window = new MainWindow(model, themes, engine.Options, launch.HideSecrets);
        launch.Prepare(window);
        window.Closing += (_, closing) =>
        {
            if (leaving) return;
            closing.Cancel = true;
            model.AskToLeave(LeaveNow);
        };
        // Человек отошёл от компьютера и заблокировал Windows: архив тоже запирается.
        SystemEvents.SessionSwitch += (_, change) =>
        {
            if (change.Reason is SessionSwitchReason.SessionLock or SessionSwitchReason.ConsoleDisconnect or SessionSwitchReason.RemoteDisconnect) engine.Lock();
        };
        window.Show();
    }

    /// <summary>Подменяет палитру: она в списке первая. Всё, что красится из неё, перекрасится само.</summary>
    private void PutOnTheme() =>
        Resources.MergedDictionaries[0] = new ResourceDictionary { Source = new Uri($"/MediaSafe;component/Ui/{(themes.IsDark ? "Dark" : "Light")}.xaml", UriKind.Relative) };

    private void Fail(Exception error)
    {
        MessageBox.Show($"Программа не смогла запуститься.\n\n{error.Message}\n\nПодробности записаны в файл {launch.Paths.Errors}", AppInfo.Name, MessageBoxButton.OK, MessageBoxImage.Error);
        Shutdown(1);
    }

    /// <summary>Вторая попытка запуска просто показывает уже открытую программу.</summary>
    public void Reveal() => Dispatcher.BeginInvoke(() => window?.Reveal());

    public void Leave() => Dispatcher.BeginInvoke(LeaveNow);

    private async void LeaveNow()
    {
        if (leaving) return;
        leaving = true;
        try
        {
            // Сначала исчезает всё расшифрованное, потом закрывается остальное.
            engine.Lock();
            window?.Hide();
            await Task.Run(engine.Stop);
        }
        catch (Exception e)
        {
            ErrorLog.Write("Закрытие", e);
        }
        finally
        {
            // Что бы ни случилось, программа не должна остаться висеть без окна.
            Shutdown();
        }
    }
}
