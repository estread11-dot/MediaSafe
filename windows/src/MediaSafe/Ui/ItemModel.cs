using System.Windows.Media.Imaging;
using CommunityToolkit.Mvvm.ComponentModel;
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

/// <summary>Материал на экране: плитка или строка списка.</summary>
public sealed partial class ItemModel(ThumbLoader loader, long chatId, string id) : ObservableObject
{
    private BitmapSource? picture;
    private string spoken = "";

    [ObservableProperty, NotifyPropertyChangedFor(nameof(Name), nameof(Caption), nameof(Comment), nameof(Length), nameof(About), nameof(Hint), nameof(Date), nameof(Size), nameof(IsMedia))]
    private ItemCard card = null!;

    [ObservableProperty, NotifyPropertyChangedFor(nameof(About))] private string category = "";
    [ObservableProperty, NotifyPropertyChangedFor(nameof(IsWaiting), nameof(Mark))] private ItemState state;
    [ObservableProperty] private double fraction;
    [ObservableProperty] private bool isPicked;

    public long ChatId { get; } = chatId;
    public string Id { get; } = id;

    /// <summary>Файл карточки: в нём же лежит миниатюра.</summary>
    public string File { get; private set; } = "";

    public string Name => Card.Name;
    public string Comment => Card.Comment;

    /// <summary>Подпись под плиткой: комментарий говорит больше, чем имя файла.</summary>
    public string Caption => Card.Comment.Length > 0 ? Card.Comment.ReplaceLineEndings(" ") : Card.Name;

    public string Glyph => Glyphs.Of(Card.Type);
    public string Kind => Glyphs.Name(Card.Type);
    public string Length => Card.Seconds > 0 ? Words.Length(Card.Seconds) : "";
    public string Size => Words.Size(Card.Size);
    public string Date => Words.Date(Card.Created);
    public string About => Category.Length > 0 ? $"{Category}, {Size}" : Size;
    public string Hint => Card.Comment.Length > 0 ? $"{Card.Name}\n{Card.Comment}" : Card.Name;
    public bool IsMedia => Card.Type != ItemType.File;
    public bool HasThumb => Card.Thumb > 0;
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
            Card = held.Card;
            spoken = "";
        }
        if (Category != inCategory)
        {
            Category = inCategory;
            spoken = "";
        }
    }

    /// <summary>Есть ли все эти слова в названии, комментарии, категории или дате.</summary>
    public bool Has(string[] words, DateTime today)
    {
        if (spoken.Length == 0) spoken = Words.Plain($"{Card.Name}\n{Card.Comment}\n{Category}\n{Kind}\n{Words.Spoken(Card.Created, today)}");
        return words.All(word => spoken.Contains(word));
    }
}
