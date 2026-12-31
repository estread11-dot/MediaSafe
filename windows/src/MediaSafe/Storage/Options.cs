using System.Text.Json;
using System.Text.Json.Serialization;
using MediaSafe.Papers;

namespace MediaSafe.Storage;

public enum ThemeChoice
{
    Light,
    Dark,

    /// <summary>Как в самой Windows.</summary>
    System,
}

/// <summary>
/// Порядок в галерее. По типу было до версии 1.6, когда всё лежало вперемешку. Теперь это то же, что по дате, а само
/// слово осталось: иначе программа не прочитала бы прежние настройки.
/// </summary>
public enum SortBy { Date, Name, Type, Size }

/// <summary>Раздел на полосе слева: всё подряд или материалы одного вида.</summary>
public enum Section
{
    All, Photos, Videos, Music, Files, Notes,

    /// <summary>Ссылки из сообщений и подписей. На полосе их нет, только в сведениях.</summary>
    Links,
}

/// <summary>Видео в ленте.</summary>
public enum FeedVideo
{
    /// <summary>Играют сами, если они не тяжёлые или уже скачаны.</summary>
    Small,

    /// <summary>Видна только картинка. Само видео скачивается, когда по нему щёлкнут.</summary>
    Picture,
}

/// <summary>Чем делать картинки для видео, когда их загружают.</summary>
public enum VideoThumbs
{
    /// <summary>Видеокартой.</summary>
    Card,

    /// <summary>Процессором. Выручает, если драйвер видеокарты сбоит.</summary>
    Processor,
}

/// <summary>Что делать, когда запись доиграла.</summary>
public enum Repeat
{
    Off,

    /// <summary>Играть эту же запись по кругу.</summary>
    One,

    /// <summary>Включать следующую, а после последней первую.</summary>
    All,
}

/// <summary>Папки на компьютере: файл, который в них положили, сам шифруется и уходит в архив.</summary>
public sealed record FolderOptions
{
    /// <summary>Главная папка. В ней лежат папки групп, а в них папки категорий.</summary>
    public required string Root { get; set; }

    /// <summary>Что делать с исходным файлом, когда он уже в Telegram: в Корзину или стереть совсем.</summary>
    public bool Erase { get; set; }

    /// <summary>Пользователь остановил шифрование: пока он сам не продолжит, новые файлы не берутся.</summary>
    public bool IsPaused { get; set; }
}

/// <summary>
/// Настройки, в которых нет ничего секретного. Группы, названия и ключи сюда не попадают.
///
/// Свойства здесь и в других записях, которые читаются из JSON, нарочно объявлены с set: со словом init вместо
/// недостающего в файле значения подставился бы ноль, а не то, что написано здесь.
/// </summary>
public sealed record Options
{
    public const long SmallestCache = 200L << 20;

    public ThemeChoice Theme { get; set; }

    /// <summary>Сколько места разрешено занимать под копии из Telegram.</summary>
    public long CacheLimit { get; set; } = 5L << 30;

    /// <summary>Через сколько минут без дела запирать архив. Ноль — не запирать.</summary>
    public int LockAfterMinutes { get; set; } = 15;

    public SortBy Sort { get; set; }
    public bool SortBackwards { get; set; }

    /// <summary>Фото и видео в галерее идут строками, а не плитками.</summary>
    public bool GalleryAsList { get; set; }

    /// <summary>Снимки, добавленные вместе, показывать одним альбомом. Иначе каждый идёт отдельным сообщением.</summary>
    public bool GroupPictures { get; set; }

    /// <summary>Справа открыты сведения о группе или категории.</summary>
    public bool ShowInfo { get; set; }

    /// <summary>Масштаб окна в процентах. Ноль — обычный.</summary>
    public int Scale { get; set; }

    /// <summary>Разделы, которые убрали с полосы слева.</summary>
    public Section[] HiddenSections { get; set; } = [];

    /// <summary>Сообщить, когда всё отправлено, если окно в это время не на виду.</summary>
    public bool TellWhenSent { get; set; } = true;

    /// <summary>Сообщить, если Telegram что-то не принял.</summary>
    public bool TellTroubles { get; set; } = true;

    /// <summary>Сообщать со звуком.</summary>
    public bool TellAloud { get; set; } = true;

    /// <summary>Громкость плеера, от нуля до единицы.</summary>
    public double Volume { get; set; } = 0.8;

    public FeedVideo FeedVideo { get; set; }
    public VideoThumbs VideoThumbs { get; set; }
    public Repeat VideoRepeat { get; set; }
    public Repeat MusicRepeat { get; set; }

    /// <summary>Пользователь подтвердил, что сохранил ключ восстановления в надёжном месте.</summary>
    public bool KeySaved { get; set; }

    /// <summary>Папки на компьютере. Null, пока пользователь их не завёл.</summary>
    public FolderOptions? Folders { get; set; }

    /// <summary>Где лежат открытые видео. Пусто — в личной папке пользователя.</summary>
    public string TrustedRoot { get; set; } = "";

    /// <summary>О том, что открытые файлы видны всем, уже сказано.</summary>
    public bool TrustExplained { get; set; }

    /// <summary>Следующее видео скачивается заранее, пока смотрят это.</summary>
    public bool NextAhead { get; set; } = true;

    /// <summary>Самой узнавать, нет ли новой версии. Ставится она только по нажатию.</summary>
    public bool CheckUpdates { get; set; } = true;

    /// <summary>Пользователь отказался от страховки, и предлагать её больше не надо.</summary>
    public bool NoInsurance { get; set; }

    /// <summary>Окно не попадает на снимки экрана и к тем, кому показывают экран.</summary>
    public bool HideOnShots { get; set; }

    /// <summary>Вместо картинок видео стоят заглушки: посторонний не увидит, что в них.</summary>
    public bool HideVideos { get; set; }

    /// <summary>Фон светлой темы. Null — обычный.</summary>
    public Paper? LightPaper { get; set; }

    /// <summary>Фон тёмной темы. Null — обычный.</summary>
    public Paper? DarkPaper { get; set; }

    /// <summary>Архив целиком сверяли с группой в последний раз.</summary>
    public DateTimeOffset CheckedAt { get; set; }
}

[JsonSourceGenerationOptions(WriteIndented = true, UseStringEnumConverter = true)]
[JsonSerializable(typeof(Options), TypeInfoPropertyName = "Saved")]
internal sealed partial class OptionsJson : JsonSerializerContext;

public sealed class OptionsStore
{
    private readonly string path;
    private readonly Lock gate = new();
    private readonly Live<Options> state;

    public OptionsStore(string path)
    {
        this.path = path;
        state = new Live<Options>(Read());
    }

    public Options Current => state.Value;

    public event Action<Options>? Changed
    {
        add => state.Changed += value;
        remove => state.Changed -= value;
    }

    public void Update(Func<Options, Options> change)
    {
        lock (gate)
        {
            var next = change(state.Value);
            if (next == state.Value) return;
            SafeFile.Write(path, JsonSerializer.SerializeToUtf8Bytes(next, OptionsJson.Default.Saved));
            state.Value = next;
        }
    }

    private Options Read()
    {
        try
        {
            return JsonSerializer.Deserialize(File.ReadAllBytes(path), OptionsJson.Default.Saved) ?? new Options();
        }
        catch (Exception e) when (e is IOException or JsonException or UnauthorizedAccessException)
        {
            return new Options();
        }
    }
}
