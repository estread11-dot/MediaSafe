using System.Windows.Media.Imaging;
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

/// <summary>Настройки. Всё применяется сразу.</summary>
public sealed partial class OptionsModel : DialogModel
{
    private readonly Engine engine;
    private readonly Themes themes;
    private readonly Action<DialogModel> ask;
    private bool isMeasuring;

    [ObservableProperty] private string cacheUsed = "";
    [ObservableProperty] private PaperView? paper;

    public OptionsModel(Engine engine, Themes themes, Action<DialogModel> ask)
    {
        (this.engine, this.themes, this.ask) = (engine, themes, ask);
        CacheChoices = With([.. new[] { 200L << 20, 1L << 30, 5L << 30, 10L << 30, 25L << 30, 50L << 30, 100L << 30 }.Select(bytes => new CacheChoice(bytes))], new CacheChoice(engine.Options.Current.CacheLimit), choice => choice.Bytes);
        LockChoices = With([.. new[] { 1, 5, 15, 30, 60, 0 }.Select(minutes => new LockChoice(minutes))], new LockChoice(engine.Options.Current.LockAfterMinutes), choice => choice.Minutes);
        Refresh();
    }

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

/// <summary>Ключ восстановления: файл или картинка с кодом для телефона. Без пароля архива он бесполезен.</summary>
public sealed partial class RecoveryModel(Engine engine) : DialogModel
{
    private const string Extension = ".mskey";
    private string text = "";

    [ObservableProperty] private BitmapSource? code;
    [ObservableProperty] private string saved = "";

    public override bool HasSecrets => true;

    /// <summary>Пароль проверяется, чтобы ключ не достался тому, кто подошёл к открытому компьютеру.</summary>
    public async Task Show(string password)
    {
        if (password.Length == 0)
        {
            Error = "Введите пароль архива.";
            return;
        }
        if (!await Try(() => Task.Run(() => text = engine.Keys.IsRight(password) ? engine.Keys.Export(password) : ""))) return;
        if (text.Length == 0) Error = "Пароль не подошёл.";
        else Code = Draw(text);
    }

    [RelayCommand]
    private async Task Save()
    {
        if (ChoosePlace() is not { } path || !await Try(() => File.WriteAllTextAsync(path, text))) return;
        Remember();
        Saved = "Ключ сохранён. Положите его копию на флешку или в другое надёжное место, отдельно от этого компьютера.";
    }

    /// <summary>Телефон прочитал код, и ключ теперь есть на двух устройствах.</summary>
    [RelayCommand]
    private void Scanned()
    {
        Remember();
        Close();
    }

    private void Remember() => engine.Options.Update(options => options with { KeySaved = true });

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
