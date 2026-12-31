using System.Windows.Media.Imaging;
using CommunityToolkit.Mvvm.ComponentModel;
using MediaSafe.Storage;
using MediaSafe.Vault;

namespace MediaSafe.Ui;

public enum ItemState
{
    /// <summary>Лежит в Telegram.</summary>
    Stored,

    /// <summary>Зашифрован и ждёт отправки.</summary>
    Waiting,

    Sending,

    /// <summary>Telegram его не принял.</summary>
    Refused,

    /// <summary>Карточка есть, а самого файла в группе нет: его ещё шлёт другое устройство, или файл удалили.</summary>
    Missing,
}

/// <summary>Лежит ли видео на этом компьютере обычным файлом.</summary>
public enum Trust
{
    None,

    /// <summary>Скачивается или ждёт своей очереди.</summary>
    Wanted,

    Open,
}

/// <summary>Материал на экране: плитка или строка списка.</summary>
public sealed partial class ItemModel(ThumbLoader loader, long chatId, string id) : ObservableObject
{
    private BitmapSource? picture;
    private string spoken = "";
    private string? linkedText;
    private IReadOnlyList<LinkRow> links = [];

    [ObservableProperty, NotifyPropertyChangedFor(nameof(Name), nameof(Heading), nameof(Caption), nameof(Comment), nameof(Length), nameof(Clock), nameof(About), nameof(Hint), nameof(Date), nameof(Size), nameof(IsMedia), nameof(Title), nameof(Detail), nameof(Listed))]
    private ItemCard card = null!;

    [ObservableProperty, NotifyPropertyChangedFor(nameof(About))] private string category = "";
    [ObservableProperty, NotifyPropertyChangedFor(nameof(IsWaiting), nameof(Mark), nameof(CanTrust))] private ItemState state;
    [ObservableProperty, NotifyPropertyChangedFor(nameof(CanTrust), nameof(IsTrusted), nameof(TrustText))] private Trust trust;

    /// <summary>Сколько уже скачано, от нуля до единицы.</summary>
    [ObservableProperty, NotifyPropertyChangedFor(nameof(TrustText))] private double trustPart;

    [ObservableProperty] private double fraction;
    [ObservableProperty] private bool isPicked;

    /// <summary>Видео, которое сейчас играет прямо в ленте.</summary>
    [ObservableProperty] private MiniPlayer? mini;

    /// <summary>Эта песня стоит в плеере.</summary>
    [ObservableProperty] private bool isCurrent;

    [ObservableProperty] private bool isPlaying;

    /// <summary>Картинка спрятана от посторонних глаз, на её месте заглушка.</summary>
    [ObservableProperty] private bool isVeiled;

    public long ChatId { get; } = chatId;
    public string Id { get; } = id;

    /// <summary>Файл карточки: в нём же лежит миниатюра.</summary>
    public string File { get; private set; } = "";

    public string Name => Card.Name;

    /// <summary>Заголовок в списке: у сообщения имени файла нет.</summary>
    public string Heading => IsNote ? Kind : Card.Name;

    public string Comment => Card.Comment;

    /// <summary>Ссылки в сообщении или подписи.</summary>
    public IReadOnlyList<LinkRow> Links
    {
        get
        {
            if (ReferenceEquals(linkedText, Card.Comment)) return links;
            linkedText = Card.Comment;
            return links = [.. Addresses.In(linkedText).Select(address => new LinkRow(this, address.Url, address.Host))];
        }
    }


    /// <summary>Подпись под плиткой: комментарий говорит больше, чем имя файла.</summary>
    public string Caption => Card.Comment.Length > 0 ? Card.Comment.ReplaceLineEndings(" ") : Card.Name;

    public string Glyph => IsNote ? "\uE8BD" : Glyphs.Of(Card.Type);
    public string Kind => IsNote ? "Сообщение" : Glyphs.Name(Card.Type);
    public string Length => Card.Seconds > 0 ? Words.Length(Card.Seconds) : "";

    /// <summary>Длина на плитке галереи: минуты там из двух цифр, как в Telegram.</summary>
    public string Clock => Length.IndexOf(':') == 1 ? "0" + Length : Length;

    public string Size => IsNote ? "" : Words.Size(Card.Size);
    public string Date => Words.Date(Card.Created);
    public string About => IsNote ? Category : Category.Length > 0 ? $"{Category}, {Size}" : Size;
    public string Hint => IsNote ? "" : Card.Comment.Length > 0 ? $"{Card.Name}\n{Card.Comment}" : Card.Name;
    public bool IsMedia => Card.Type != ItemType.File;
    public bool HasThumb => Card.Thumb > 0;

    /// <summary>Текстовое сообщение.</summary>
    public bool IsNote => Card.IsNote;

    /// <summary>К какому разделу относится.</summary>
    public static Section SectionOf(ItemCard card) => card.Type switch
    {
        ItemType.Photo => Section.Photos,
        ItemType.Video => Section.Videos,
        ItemType.Audio => Section.Music,
        _ => card.IsNote ? Section.Notes : Section.Files,
    };

    /// <summary>Как материал выглядит в списке слева, когда он последний.</summary>
    public string Preview => Card.Comment.Length > 0 ? Caption : Card.Type switch
    {
        ItemType.Photo => "Фотография",
        ItemType.Video => "Видео",
        _ => Title,
    };

    /// <summary>В ленте показывается картинкой.</summary>
    public bool IsVisual => HasThumb && Card.Type is ItemType.Photo or ItemType.Video;

    /// <summary>Ширина к высоте.</summary>
    public double Ratio => Card is { Width: > 0, Height: > 0 } ? (double)Card.Width / Card.Height : 4.0 / 3;

    /// <summary>Когда материал добавили, по часам этого компьютера.</summary>
    public DateTime Added { get; private set; }

    /// <summary>Название в ленте. У песни расширение ни к чему.</summary>
    public string Title => Card.Comment.Length > 0 ? Caption : Card.Type == ItemType.Audio ? Path.GetFileNameWithoutExtension(Card.Name) : Card.Name;

    public bool CanTrust => Card.Type == ItemType.Video && Trust == Trust.None && State != ItemState.Missing;
    public bool IsTrusted => Trust != Trust.None;

    /// <summary>Рядом со значком: сколько уже готово.</summary>
    public string TrustText => Trust != Trust.Wanted ? "" : TrustPart > 0 ? $"{TrustPart * 100:0} %" : "в очереди";

    public string Detail => Length.Length > 0 ? $"{Length}, {Size}" : Size;

    /// <summary>Вторая строка в галерее.</summary>
    public string Listed => IsNote ? Date : $"{Detail}, {Date}";

    public bool IsWaiting => State is not ItemState.Stored;

    public string Mark => State switch
    {
        ItemState.Waiting => "Ждёт отправки",
        ItemState.Sending => "Отправляется",
        ItemState.Refused => "Telegram не принял",
        ItemState.Missing => "Файла пока нет в Telegram",
        _ => "",
    };

    /// <summary>Миниатюра. Пока её нет на экране, она не скачивается и не расшифровывается.</summary>
    public BitmapSource? Picture
    {
        get => picture;
        set => SetProperty(ref picture, value);
    }

    partial void OnIsVeiledChanged(bool value)
    {
        // Спрятанное и в памяти держать незачем.
        if (value) Picture = null;
        else if (Watchers > 0) loader.Ask(this);
    }

    /// <summary>Сколько элементов экрана сейчас показывают этот материал.</summary>
    public int Watchers { get; private set; }

    public void Watch()
    {
        Watchers++;
        loader.Ask(this);
    }

    public void Unwatch() => Watchers--;

    public void Show(Held<ItemCard> held, string inCategory)
    {
        if (File != held.File)
        {
            // Миниатюра у исправленной карточки прежняя, а вот заново запросить её надо по новому имени.
            File = held.File;
            Added = held.Card.AddedAt.ToLocalTime().DateTime;
            Card = held.Card;
            spoken = "";
        }
        if (Category != inCategory)
        {
            Category = inCategory;
            spoken = "";
        }
    }

    /// <summary>Добавлен или снят в этот день.</summary>
    public bool IsFrom(DateTime day, bool anyYear) => new[] { Added, Card.Created.ToLocalTime().DateTime }.Any(moment => anyYear ? (moment.Day, moment.Month) == (day.Day, day.Month) : moment.Date == day);

    /// <summary>Есть ли эти слова в названии, комментарии или категории. Даты не в счёт: «12 января» заканчивается так же, как «2 января».</summary>
    public bool Says(string text) => Words.Plain($"{Card.Name}\n{Card.Comment}\n{Category}").Contains(text);

    /// <summary>Есть ли все эти слова в названии, комментарии, категории или дате.</summary>
    public bool Has(IReadOnlyList<string> words, DateTime today)
    {
        if (spoken.Length == 0) spoken = Words.Plain($"{Card.Name}\n{Card.Comment}\n{Category}\n{Kind}\n{Words.Spoken(Card.Created, today)}\n{Words.Spoken(Card.AddedAt, today)}");
        return words.All(word => spoken.Contains(word));
    }
}
