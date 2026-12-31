using System.Windows.Threading;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Work;

namespace MediaSafe.Ui;

/// <summary>Всё, что видно в окне: первый запуск, замок или главная часть, а поверх них — окошки.</summary>
public sealed partial class AppModel : ObservableObject
{
    private static readonly TimeSpan NoticeTime = TimeSpan.FromSeconds(6), LongNoticeTime = TimeSpan.FromSeconds(20);

    private readonly Engine engine;
    private readonly Themes themes;
    private readonly TimeProvider time;
    private readonly Dispatcher dispatcher = Dispatcher.CurrentDispatcher;
    private readonly DispatcherTimer timer;

    /// <summary>Окошки лежат стопкой: вопрос поверх настроек не закрывает сами настройки.</summary>
    private readonly List<DialogModel> dialogs = [];

    /// <summary>Вопрос перед закрытием.</summary>
    private QuestionModel? goodbye;

    /// <summary>Что из выбранного не попало в архив. Окошко висит, пока его не закроет сам пользователь.</summary>
    private NoteModel? report;

    /// <summary>Долгое кино досмотреть успеешь, а музыка, забытая по кругу, архив открытым не держит.</summary>
    private static readonly TimeSpan LongestPlaying = TimeSpan.FromHours(4);

    private DateTimeOffset touched, handled;
    private DateTimeOffset noticeUntil;
    private int ticks;
    private bool isWatched = true;

    /// <summary>Сколько файлов уходит в этот раз и сказано ли уже, что Telegram что-то не принял.</summary>
    private int leaving;
    private bool isTroubleTold;

    [ObservableProperty] private object? screen;
    [ObservableProperty] private DialogModel? dialog;
    [ObservableProperty] private string notice = "";
    [ObservableProperty, NotifyPropertyChangedFor(nameof(CanShowFile))] private string? noticeFile;

    public AppModel(Engine engine, Themes themes, TimeProvider time)
    {
        (this.engine, this.themes, this.time) = (engine, themes, time);
        touched = handled = time.GetUtcNow();
        engine.Keys.Changed += _ => dispatcher.BeginInvoke(ShowScreen);
        engine.Reserve.Restored += (chatId, count) => dispatcher.BeginInvoke(() =>
        {
            if (Screen is ShellModel && engine.Catalog.Find(chatId) is { } archive) Tell($"Из группы «{archive.Title}» в самом Telegram удалили {Words.Items(count)}. Программа вернула всё из запасной группы.", null, LongNoticeTime);
        });
        timer = new DispatcherTimer(TimeSpan.FromMilliseconds(250), DispatcherPriority.Background, (_, _) => Tick(), dispatcher);
        ShowScreen();
        // Стереть открытое можно и без пароля, поэтому спрашиваем раньше, чем его введут.
        if (engine.Trusted.WasLeft) Ask(TrustBoxes.Left(engine));
        timer.Start();
    }

    /// <summary>Есть новость, а окно может быть не на виду: значок на панели задач должен мигнуть.</summary>
    public event Action<bool>? Attention;

    /// <summary>Окно на экране: без него незачем тратить силы на обновление картинки.</summary>
    public bool IsWatched
    {
        get => isWatched;
        set
        {
            if (isWatched == value) return;
            isWatched = value;
            Shell?.Watch(value);
        }
    }

    public bool CanShowFile => NoticeFile is not null;
    public ShellModel? Shell => Screen as ShellModel;

    /// <summary>На экране ключи, код или пароль: снимать его нельзя.</summary>
    public bool HasSecrets => Dialog?.HasSecrets == true || Screen is SetupModel { HasSecrets: true } or LockModel;

    /// <summary>Пользователь что-то делает: время до блокировки считается заново.</summary>
    public void Touch() => touched = handled = time.GetUtcNow();

    private void ShowScreen()
    {
        var state = engine.Keys.State;
        // Архив заперли. Всё, что было открыто, исчезает вместе с ключом.
        if (state != LockState.Open && Screen is ShellModel old) old.Dispose();
        if (state != LockState.Open && Screen is not SetupModel) CloseAll();
        if (state == LockState.Locked)
        {
            if (Screen is SetupModel setup) setup.Dispose();
            if (Screen is not LockModel) Screen = new LockModel(engine, Ask);
            return;
        }
        if (state == LockState.Open && !engine.Catalog.All.IsEmpty && engine.Account.State.Value is SignIn.Ready or SignIn.Loading)
        {
            // Первый запуск сам решает, когда он закончен: ему ещё надо сохранить ключ.
            if (Screen is not (ShellModel or SetupModel)) ShowShell();
        }
        else if (Screen is not SetupModel) ShowSetup();
    }

    private void ShowSetup()
    {
        var setup = new SetupModel(engine, Ask);
        setup.Finished += () =>
        {
            setup.Dispose();
            CloseAll();
            ShowShell();
        };
        Screen = setup;
    }

    private void ShowShell()
    {
        Touch();
        Screen = new ShellModel(engine, themes, Ask, Tell);
    }

    private void Ask(DialogModel next)
    {
        next.Closed += () =>
        {
            dialogs.Remove(next);
            Dialog = dialogs.LastOrDefault();
            Dialog?.Refresh();
        };
        dialogs.Add(next);
        Dialog = next;
    }

    private void CloseAll()
    {
        // Окошко с сохранением копии должно узнать, что его закрыли, и прервать работу.
        foreach (var open in dialogs.ToList()) open.Close();
        dialogs.Clear();
        (Dialog, Notice, NoticeFile) = (null, "", null);
    }

    private void Tell(string text, string? file) => Tell(text, file, NoticeTime);

    private void Tell(string text, string? file, TimeSpan patience) => (Notice, NoticeFile, noticeUntil) = (text, file, time.GetUtcNow() + patience);

    [RelayCommand]
    private void ShowFile()
    {
        if (NoticeFile is { } path) Links.Show(path);
    }

    private void Report(ImportSummary summary)
    {
        const int shown = 6;
        var sure = summary.Known.Where(known => known.Twin.IsSure).ToList();
        var troubles = summary.Failed.Select(failure => $"«{failure.Job.Draft.Name}»: {Messages.Of(failure.Reason)}")
            .Concat(summary.Known.Where(known => !known.Twin.IsSure).Select(known => $"«{known.Job.Draft.Name}»: похоже, уже есть в архиве, но проверить это без связи нельзя.")).ToList();
        if (troubles.Count == 0)
        {
            var parts = new List<string>();
            // Сказать «в архиве» рано: файл ещё уходит, а человек после этих слов стёр бы исходный.
            if (summary.Added > 0) parts.Add($"Зашифровано: {Words.Files(summary.Added)}. Когда всё уйдёт в Telegram, полоска «Отправляю» исчезнет");
            if (sure.Count > 0) parts.Add(sure.Count == 1 ? $"«{sure[0].Job.Draft.Name}» уже есть в архиве, второй раз не добавляю" : $"Уже были в архиве: {sure.Count}");
            Tell(string.Join(". ", parts) + ".", null);
            engine.Importer.ReportSeen();
            return;
        }
        var text = string.Join("\n", troubles.Take(shown)) + (troubles.Count > shown ? $"\nИ ещё {troubles.Count - shown}." : "");
        report = new NoteModel(troubles.Count == 1 ? "Файл не добавлен" : $"Не добавлено: {Words.Files(troubles.Count)}", text + "\n\nИсходные файлы остались на своих местах. Не удаляйте их: в архиве этих файлов нет.");
        report.Closed += () =>
        {
            report = null;
            // Окошко могла закрыть и блокировка. Тогда человек его, возможно, и не видел: покажем снова.
            if (engine.Keys.State == LockState.Open) engine.Importer.ReportSeen();
        };
        Ask(report);
    }

    private void Tick()
    {
        ticks++;
        var now = time.GetUtcNow();
        if (Notice.Length > 0 && now > noticeUntil) (Notice, NoticeFile) = ("", null);
        // Архив бывает открыт и на экране входа: идёт первый запуск или Telegram завершил сеанс.
        if (engine.Keys.State == LockState.Open)
        {
            var limit = engine.Options.Current.LockAfterMinutes;
            // Пока идёт видео или музыка, человек на месте, хоть и не трогает мышь. Но запись могла и застрять без связи.
            // Открытые видео тоже ждут конца: запертый архив их не расшифрует.
            var isHeld = Shell?.Viewer?.Player is { IsMoving: true } || Shell?.Music?.Player is { IsMoving: true } || engine.Trusted.View is { Id.Length: > 0, Trouble: null };
            if (isHeld && now - handled < LongestPlaying || Dialog is SavingModel { IsWorking: true }) touched = now;
            if (limit > 0 && now - touched > TimeSpan.FromMinutes(limit))
            {
                engine.Lock();
                return;
            }
        }
        if (Screen is ShellModel)
        {
            if (report is null && engine.Importer.Report is { } summary) Report(summary);
            if (engine.Account.State.Value is not (SignIn.Ready or SignIn.Loading))
            {
                Shell!.Dispose();
                CloseAll();
                ShowSetup();
                return;
            }
        }
        LookAtOutbox();
        if (!IsWatched) return;
        (Screen as LockModel)?.Refresh();
        // Пока каталог читается, он меняется непрерывно. Перерисовывать всё чаще раза в секунду незачем.
        if (!engine.Synchronizer.View.IsBusy || ticks % 4 == 0) Shell?.Refresh(calm: true);
        else Shell?.Status.Refresh(now);
        if (ticks % 4 == 0) Dialog?.Refresh();
    }

    /// <summary>Замечает, когда всё ушло или когда Telegram что-то не принял. Работает и при запертом архиве.</summary>
    private void LookAtOutbox()
    {
        var (shipments, options) = (engine.Outbox.Items, engine.Options.Current);
        var isTrouble = shipments.Any(shipment => engine.Uploader.TroubleOf(shipment.Id) is not null);
        if (isTrouble && !isTroubleTold && options.TellTroubles) Attention?.Invoke(options.TellAloud);
        isTroubleTold = isTrouble;
        if (!shipments.IsEmpty) leaving = Math.Max(leaving, shipments.Length);
        else if (leaving > 0)
        {
            if (options.TellWhenSent) Attention?.Invoke(options.TellAloud);
            leaving = 0;
        }
    }

    /// <summary>Что ещё не сделано. Пусто, если всё готово.</summary>
    private string Unfinished() => engine.Importer.View is { } import
        ? $"Ещё не зашифровано: {Words.Files(import.Total - import.Number + 1)}. Программа продолжит, когда вы откроете её снова и введёте пароль. До этого не удаляйте и не переносите исходные файлы."
        : engine.Outbox.Items.Length is > 0 and var left ? $"Ещё не отправлено: {Words.Files(left)}. Они уже зашифрованы и уйдут, когда вы откроете программу снова." : "";

    /// <summary>
    /// Закрывает программу. Если что-то ещё не отправлено или видео лежат на диске открытыми, сначала спрашивает. Работает
    /// и при запертом архиве.
    /// </summary>
    public void AskToLeave(Action leave)
    {
        // Крестик нажали ещё раз, а вопрос уже на экране.
        if (goodbye is not null && Dialog == goodbye) return;
        engine.Trusted.Look();
        var unfinished = Unfinished();
        if (engine.Trusted.OnDisk.Count > 0) goodbye = TrustBoxes.Leave(engine, unfinished, leave);
        else if (unfinished.Length > 0) goodbye = new QuestionModel("Закрыть программу?", unfinished, "Закрыть", () =>
        {
            leave();
            return Task.CompletedTask;
        });
        else
        {
            leave();
            return;
        }
        goodbye.Closed += () => goodbye = null;
        Ask(goodbye);
    }
}
