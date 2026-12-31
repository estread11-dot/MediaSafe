using System.Windows.Media.Imaging;
using System.Windows.Threading;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MediaSafe.Papers;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using QRCoder;

namespace MediaSafe.Ui;

/// <summary>Сколько места отвести под копии.</summary>
public sealed record CacheChoice(long Bytes)
{
    public string Text => Words.Size(Bytes);
}

/// <summary>Через сколько минут запирать.</summary>
public sealed record LockChoice(int Minutes)
{
    public string Text => Minutes == 0 ? "Никогда" : $"Через {Words.Count(Minutes, "минуту", "минуты", "минут")}";
}

/// <summary>Страницы настроек. Называются так же, как в Telegram, а внутри то, что есть в этой программе.</summary>
public enum OptionsPage { Main, Account, Notices, Privacy, Chats, Folders, Advanced, Sound, Motion }

/// <summary>Переключатель раздела на полосе слева.</summary>
public sealed class SectionSwitch(OptionsStore options, Section section, string title)
{
    public string Title { get; } = title;

    public bool IsOn
    {
        get => !options.Current.HiddenSections.Contains(section);
        set => options.Update(known => known with { HiddenSections = value ? [.. known.HiddenSections.Where(hidden => hidden != section)] : [.. known.HiddenSections.Append(section).Distinct()] });
    }
}

/// <summary>Настройки. Всё применяется сразу.</summary>
public sealed partial class OptionsModel : DialogModel
{
    private readonly Engine engine;
    private readonly Themes themes;
    private readonly Action<DialogModel> ask;
    private readonly DispatcherTimer scaling;
    private bool isMeasuring;

    [ObservableProperty, NotifyPropertyChangedFor(nameof(Title), nameof(IsMain))] private OptionsPage page;
    [ObservableProperty] private string cacheUsed = "";

    /// <summary>Масштаб на ползунке, в процентах.</summary>
    [ObservableProperty, NotifyPropertyChangedFor(nameof(ScaleText), nameof(IsUsualScale))] private double scale;
    [ObservableProperty] private PaperView? paper;

    // Открытые видео
    [ObservableProperty] private string trustedRoot = "";
    [ObservableProperty] private string trustedUsed = "";
    [ObservableProperty] private string trustedError = "";
    [ObservableProperty] private bool hasTrusted;

    private readonly Func<long, Emblem> emblemOf;

    /// <param name="engine">Программа без окна.</param>
    /// <param name="themes">Светлая или тёмная тема.</param>
    /// <param name="ask">Показать окошко.</param>
    /// <param name="emblemOf">Логотип группы: он виден в страховке.</param>
    public OptionsModel(Engine engine, Themes themes, Action<DialogModel> ask, Func<long, Emblem> emblemOf)
    {
        (this.engine, this.themes, this.ask, this.emblemOf) = (engine, themes, ask, emblemOf);
        CacheChoices = With([.. new[] { 200L << 20, 1L << 30, 5L << 30, 10L << 30, 25L << 30, 50L << 30, 100L << 30 }.Select(bytes => new CacheChoice(bytes))], new CacheChoice(engine.Options.Current.CacheLimit), choice => choice.Bytes);
        LockChoices = With([.. new[] { 1, 5, 15, 30, 60, 0 }.Select(minutes => new LockChoice(minutes))], new LockChoice(engine.Options.Current.LockAfterMinutes), choice => choice.Minutes);
        Sections = [.. SectionTab.Names.Where(name => name.Section != Section.All).Select(name => new SectionSwitch(engine.Options, name.Section, name.Title))];
        scale = engine.Options.Current.Scale is > 0 and var percent ? percent : Usual;
        // Окно меняет размер, только когда ползунок отпустили: иначе он уезжал бы из-под мыши.
        scaling = new DispatcherTimer(TimeSpan.FromMilliseconds(200), DispatcherPriority.Background, (_, _) => ApplyScale(), Dispatcher.CurrentDispatcher);
        scaling.Stop();
        Closed += scaling.Stop;
        Refresh();
    }

    public string Title => Page switch
    {
        OptionsPage.Account => "Мой аккаунт",
        OptionsPage.Notices => "Уведомления и звуки",
        OptionsPage.Privacy => "Конфиденциальность",
        OptionsPage.Chats => "Настройки чатов",
        OptionsPage.Folders => "Папки с чатами",
        OptionsPage.Advanced => "Продвинутые настройки",
        OptionsPage.Sound => "Звук и видео",
        OptionsPage.Motion => "Заряд батареи и анимация",
        _ => "Настройки",
    };

    public bool IsMain => Page == OptionsPage.Main;

    [RelayCommand]
    private void Open(OptionsPage to) => Page = to;

    /// <summary>Со страницы — к списку страниц, и только оттуда наружу.</summary>
    public override bool StepBack()
    {
        if (IsMain) return false;
        Page = OptionsPage.Main;
        return true;
    }

    [RelayCommand]
    private void Back() => StepBack();

    // Масштаб

    public const double Usual = 100, Smallest = 80, Largest = 200;

    public string ScaleText => $"{Scale:0}%";

    public bool IsUsualScale
    {
        get => Scale == Usual;
        set
        {
            if (value) Scale = Usual;
            else if (IsUsualScale) Scale = 125;
        }
    }

    partial void OnScaleChanged(double value)
    {
        scaling.Stop();
        scaling.Start();
    }

    private void ApplyScale()
    {
        if (System.Windows.Input.Mouse.LeftButton == System.Windows.Input.MouseButtonState.Pressed) return;
        scaling.Stop();
        engine.Options.Update(options => options with { Scale = Scale == Usual ? 0 : (int)Scale });
    }

    // Уведомления

    public bool TellWhenSent
    {
        get => engine.Options.Current.TellWhenSent;
        set => engine.Options.Update(options => options with { TellWhenSent = value });
    }

    public bool TellTroubles
    {
        get => engine.Options.Current.TellTroubles;
        set => engine.Options.Update(options => options with { TellTroubles = value });
    }

    public bool TellAloud
    {
        get => engine.Options.Current.TellAloud;
        set => engine.Options.Update(options => options with { TellAloud = value });
    }

    // Лента

    /// <summary>Снимки, добавленные вместе, собирать в альбом.</summary>
    public bool GroupsPictures
    {
        get => engine.Options.Current.GroupPictures;
        set => engine.Options.Update(options => options with { GroupPictures = value });
    }

    public IReadOnlyList<SectionSwitch> Sections { get; }

    // Звук

    public double Volume
    {
        get => engine.Options.Current.Volume;
        set => engine.Options.Update(options => options with { Volume = Math.Round(value, 2) });
    }

    public Repeat VideoRepeat
    {
        get => engine.Options.Current.VideoRepeat;
        set
        {
            engine.Options.Update(options => options with { VideoRepeat = value });
            OnPropertyChanged();
        }
    }

    public Repeat MusicRepeat
    {
        get => engine.Options.Current.MusicRepeat;
        set
        {
            engine.Options.Update(options => options with { MusicRepeat = value });
            OnPropertyChanged();
        }
    }

    /// <summary>Инструкция ложится рядом с программой, когда её ставит установщик.</summary>
    public bool HasHelp => File.Exists(Links.Help);

    [RelayCommand]
    private static void OpenHelp() => Links.Site(Links.Help);

    [RelayCommand]
    private void OpenFolders() => ask(new FoldersModel(engine, ask));

    [RelayCommand]
    private void OpenInsurance() => ask(new InsuranceModel(engine, emblemOf, ask));

    [RelayCommand]
    private void ShowAbout() => ask(NoteModel.About());

    public string Account => engine.Account.State.Value is SignIn.Ready { Name.Length: > 0 } ready ? ready.Name : "Telegram";
    public string Initial => Glyphs.Initial(Account);
    public string Version => $"{AppInfo.Name} {AppInfo.Version}";
    public IReadOnlyList<CacheChoice> CacheChoices { get; }
    public IReadOnlyList<LockChoice> LockChoices { get; }

    public CacheChoice CacheLimit
    {
        get => CacheChoices.First(choice => choice.Bytes == engine.Options.Current.CacheLimit);
        set => engine.Options.Update(options => options with { CacheLimit = value.Bytes });
    }

    public LockChoice LockAfter
    {
        get => LockChoices.First(choice => choice.Minutes == engine.Options.Current.LockAfterMinutes);
        set => engine.Options.Update(options => options with { LockAfterMinutes = value.Minutes });
    }

    public ThemeChoice Theme
    {
        get => engine.Options.Current.Theme;
        set
        {
            engine.Options.Update(options => options with { Theme = value });
            Paper = engine.Papers.Current(themes.IsDark);
        }
    }

    /// <summary>Окно не видно на снимках экрана и тем, кому показывают экран.</summary>
    public bool HideOnShots
    {
        get => engine.Options.Current.HideOnShots;
        set => engine.Options.Update(options => options with { HideOnShots = value });
    }

    /// <summary>Вместо картинок видео стоят заглушки, и в ленте видео сами не играют.</summary>
    public bool HideVideos
    {
        get => engine.Options.Current.HideVideos;
        set => engine.Options.Update(options => options with { HideVideos = value });
    }

    /// <summary>Видео в ленте играют сами. Иначе видна только картинка, а само видео скачивается по щелчку.</summary>
    public bool PlaysInFeed
    {
        get => engine.Options.Current.FeedVideo == FeedVideo.Small;
        set => engine.Options.Update(options => options with { FeedVideo = value ? FeedVideo.Small : FeedVideo.Picture });
    }

    public bool ShowsPictures
    {
        get => !PlaysInFeed;
        set => PlaysInFeed = !value;
    }

    // Обновления

    [ObservableProperty] private string updateState = $"У вас версия {UpdateModel.Short(AppInfo.Version)}.";
    [ObservableProperty] private bool isChecking;
    [ObservableProperty] private string updateName = "";

    public bool CheckUpdates
    {
        get => engine.Options.Current.CheckUpdates;
        set => engine.Options.Update(options => options with { CheckUpdates = value });
    }

    [RelayCommand]
    private async Task CheckUpdate()
    {
        if (IsChecking) return;
        (IsChecking, UpdateState) = (true, "Проверяю…");
        try
        {
            var found = await engine.Updates.Check();
            UpdateState = found is null ? $"У вас последняя версия, {UpdateModel.Short(AppInfo.Version)}." : $"Вышла версия {UpdateModel.Short(found.Version)}.";
        }
        catch (Exception e) when (e is System.Net.Http.HttpRequestException or IOException or OperationCanceledException or Work.UpdateBrokenException)
        {
            UpdateState = UpdateModel.Explain(e);
        }
        IsChecking = false;
        Refresh();
    }

    [RelayCommand]
    private void OpenUpdate()
    {
        if (engine.Updates.Found is { } release) ask(new UpdateModel(engine, release));
    }

    /// <summary>Пока смотрят одно видео, следующее уже скачивается.</summary>
    public bool NextAhead
    {
        get => engine.Options.Current.NextAhead;
        set => engine.Options.Update(options => options with { NextAhead = value });
    }

    /// <summary>Картинки для загружаемых видео делает видеокарта. Иначе — процессор.</summary>
    public bool ThumbsByCard
    {
        get => engine.Options.Current.VideoThumbs == VideoThumbs.Card;
        set => engine.Options.Update(options => options with { VideoThumbs = value ? VideoThumbs.Card : VideoThumbs.Processor });
    }

    public bool ThumbsByProcessor
    {
        get => !ThumbsByCard;
        set => ThumbsByCard = !value;
    }

    private static IReadOnlyList<T> With<T, TKey>(List<T> choices, T current, Func<T, TKey> key)
    {
        if (!choices.Any(choice => Equals(key(choice), key(current)))) choices.Add(current);
        return choices;
    }

    public override void Refresh()
    {
        Paper = engine.Papers.Current(themes.IsDark);
        UpdateName = engine.Updates.Found is { } found ? $"Обновить до {UpdateModel.Short(found.Version)}" : "";
        TrustedRoot = engine.Trusted.Root;
        var (count, size) = engine.Trusted.OnDisk;
        (HasTrusted, TrustedUsed) = (count > 0, count == 0 ? "Сейчас там ничего нет." : $"Сейчас там {Words.Videos(count)}, {Words.Size(size)}.");
        if (isMeasuring) return;
        isMeasuring = true;
        Measure().Watch("Размер кеша");
    }

    private async Task Measure()
    {
        CacheUsed = $"Сейчас занято {Words.Size(await Task.Run(() => engine.Cache.Size))}";
        isMeasuring = false;
    }

    [RelayCommand]
    private void OpenTrusted() => Links.Folder(TrustedRoot);

    [RelayCommand]
    private void EraseTrusted() => ask(TrustBoxes.Erase(engine, _ => true));

    [RelayCommand]
    private void ChooseTrustedRoot()
    {
        var dialog = new Microsoft.Win32.OpenFolderDialog { Title = "Где держать открытые видео" };
        if (dialog.ShowDialog() == true) TakeTrustedRoot(dialog.FolderName);
    }

    /// <summary>Другое место для новых открытых видео. Те, что уже есть, остаются на прежнем.</summary>
    internal void TakeTrustedRoot(string folder)
    {
        // В выбранной папке могут лежать чужие вещи, поэтому свои складываем в отдельную.
        var place = string.Equals(Path.GetFileName(Path.TrimEndingDirectorySeparator(folder)), AppPaths.OpenedName, StringComparison.OrdinalIgnoreCase) ? folder : Path.Combine(folder, AppPaths.OpenedName);
        TrustedError = Files.Places.Refusal(place) ?? Files.Places.Clash(place, engine.Options.Current.Folders?.Root, "Внутри «Папок на компьютере» открытые видео снова бы зашифровались и ушли в Telegram. Выберите другую.") ?? "";
        if (TrustedError.Length > 0) return;
        engine.Options.Update(options => options with { TrustedRoot = place == engine.Trusted.Usual ? "" : place });
        Refresh();
    }

    [RelayCommand]
    private void ClearCache() => ask(new QuestionModel("Очистить кеш?",
        "С этого компьютера сотрутся зашифрованные копии. В Telegram всё останется, и материалы скачаются снова, когда понадобятся.", "Очистить", () => Task.Run(engine.Cache.Clear)));

    [RelayCommand]
    private void OpenGallery() => ask(new PaperGalleryModel(engine, themes, ask));

    /// <summary>Сразу к выбору картинки на компьютере, минуя галерею.</summary>
    [RelayCommand]
    private async Task ChoosePicture()
    {
        var gallery = new PaperGalleryModel(engine, themes, ask);
        await gallery.ChooseFileCommand.ExecuteAsync(null);
        Error = gallery.Error;
    }

    [RelayCommand]
    private void ChangePassword() => ask(new PasswordModel(engine));

    [RelayCommand]
    private void SaveKey() => ask(new RecoveryModel(engine));

    [RelayCommand]
    private void LinkPhone() => ask(new LinkModel(engine));

    [RelayCommand]
    private void ShowPrivacy() => ask(new PrivacyModel());

    [RelayCommand]
    private void SignOut() => ask(new QuestionModel("Выйти из Telegram?",
        "Архив и ключ останутся на этом компьютере, но отправлять и скачивать файлы нельзя будет, пока вы не войдёте снова.", "Выйти", engine.Account.SignOut, dangerous: true));
}

/// <summary>Смена пароля. Ключ архива при этом прежний, поэтому перешифровывать ничего не нужно.</summary>
public sealed partial class PasswordModel(Engine engine) : DialogModel
{
    public override bool HasSecrets => true;

    [ObservableProperty] private bool isDone;

    public async Task Change(string old, string next, string again)
    {
        if (next.Length < KeyStore.ShortestPassword) Error = $"Нужно не меньше {KeyStore.ShortestPassword} знаков. Лучше всего фраза из нескольких слов.";
        else if (next != again) Error = "Новые пароли не совпадают.";
        else
        {
            var fits = false;
            if (!await Try(() => Task.Run(() => fits = engine.Keys.ChangePassword(old, next)))) return;
            if (!fits)
            {
                Error = "Прежний пароль не подошёл.";
                return;
            }
            // Сохранённый раньше ключ открывается прежним паролем, об этом надо помнить.
            engine.Options.Update(options => options with { KeySaved = false });
            IsDone = true;
        }
    }
}

/// <summary>Ключ восстановления: файл, который открывает архив, если с этим компьютером что-то случится. Без пароля он бесполезен.</summary>
public sealed partial class RecoveryModel(Engine engine) : DialogModel
{
    private const string Extension = ".mskey";

    [ObservableProperty] private bool isDone;

    public override bool HasSecrets => true;

    /// <summary>Пароль проверяется, чтобы ключ не достался тому, кто подошёл к открытому компьютеру.</summary>
    public async Task Save(string password)
    {
        if (password.Length == 0)
        {
            Error = "Введите пароль архива.";
            return;
        }
        var text = "";
        if (!await Try(() => Task.Run(() => text = engine.Keys.IsRight(password) ? engine.Keys.Export(password) : ""))) return;
        if (text.Length == 0)
        {
            Error = "Пароль не подошёл.";
            return;
        }
        if (ChoosePlace() is not { } path || !await Try(() => File.WriteAllTextAsync(path, text))) return;
        engine.Options.Update(options => options with { KeySaved = true });
        IsDone = true;
    }

    public static string? ChoosePlace()
    {
        var dialog = new Microsoft.Win32.SaveFileDialog { Title = "Куда сохранить ключ восстановления", FileName = "Ключ МедиаСейфа" + Extension, Filter = $"Ключ восстановления (*{Extension})|*{Extension}" };
        return dialog.ShowDialog() == true ? dialog.FileName : null;
    }

    public static string? ChooseFile()
    {
        var dialog = new Microsoft.Win32.OpenFileDialog { Title = "Ключ восстановления", Filter = $"Ключ восстановления (*{Extension})|*{Extension}|Все файлы|*.*" };
        return dialog.ShowDialog() == true ? dialog.FileName : null;
    }
}

/// <summary>Подключение телефона: код на экране, в котором зашифровано всё, что иначе пришлось бы набирать.</summary>
public sealed partial class LinkModel(Engine engine) : DialogModel
{
    [ObservableProperty] private BitmapSource? code;

    public override bool HasSecrets => true;

    /// <summary>Пароль проверяется, чтобы код не достался тому, кто подошёл к открытому компьютеру.</summary>
    public async Task Show(string password)
    {
        if (password.Length == 0)
        {
            Error = "Введите пароль архива.";
            return;
        }
        string? text = null;
        if (!await Try(async () => text = await engine.Link(password))) return;
        if (text is null) Error = "Пароль не подошёл.";
        else Code = Draw(text);
    }

    /// <summary>Ключ теперь есть на двух устройствах, и напоминать о нём незачем.</summary>
    [RelayCommand]
    private void Scanned()
    {
        engine.Options.Update(options => options with { KeySaved = true });
        Close();
    }

    private static BitmapSource Draw(string text)
    {
        using var generator = new QRCodeGenerator();
        using var data = generator.CreateQrCode(text, QRCodeGenerator.ECCLevel.M);
        const int cell = 6;
        // Белые поля вокруг уже входят в рисунок.
        var side = data.ModuleMatrix.Count;
        var pixels = new byte[side * cell * side * cell];
        for (var y = 0; y < side * cell; y++)
            for (var x = 0; x < side * cell; x++) pixels[y * side * cell + x] = data.ModuleMatrix[y / cell][x / cell] ? (byte)0 : (byte)255;
        var picture = BitmapSource.Create(side * cell, side * cell, 96, 96, System.Windows.Media.PixelFormats.Gray8, null, pixels, side * cell);
        picture.Freeze();
        return picture;
    }
}
