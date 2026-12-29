using CommunityToolkit.Mvvm.ComponentModel;
using MediaSafe.Storage;

namespace MediaSafe.Ui;

/// <summary>Раздел на синей полосе слева: всё подряд или материалы одного вида.</summary>
public sealed partial class SectionTab(Section section, string title) : ObservableObject
{
    [ObservableProperty] private string badge = "";

    /// <summary>Число на кружке — это то, что ещё не отправлено. Иначе просто сколько материалов.</summary>
    [ObservableProperty] private bool isWaiting;

    [ObservableProperty] private bool isActive;

    /// <summary>Разделы и их названия, сверху вниз.</summary>
    public static IReadOnlyList<(Section Section, string Title)> Names { get; } = [(Section.All, "Все чаты"), (Section.Photos, "Фото"), (Section.Videos, "Видео"), (Section.Music, "Музыка"), (Section.Files, "Файлы"), (Section.Notes, "Сообщения")];

    /// <summary>Сколько в разделе материалов.</summary>
    internal int Total { get; set; }

    public Section Section { get; } = section;
    public string Title { get; } = title;

    public override string ToString() => Title;
}

/// <summary>Строка в списке, как чат в Telegram: логотип, название, последнее сообщение и время.</summary>
public abstract partial class PlaceRow(long chatId) : ObservableObject
{
    [ObservableProperty] private string title = "";
    [ObservableProperty] private Emblem? emblem;

    /// <summary>Сколько здесь материалов.</summary>
    [ObservableProperty] private string count = "";

    /// <summary>Сколько из них ещё не отправлено.</summary>
    [ObservableProperty] private string badge = "";

    /// <summary>Когда добавили последнее.</summary>
    [ObservableProperty] private string time = "";

    /// <summary>В какой категории лежит последнее. Стоит перед текстом, как имя отправителя.</summary>
    [ObservableProperty] private string author = "";

    /// <summary>Последнее сообщение словами.</summary>
    [ObservableProperty] private string preview = "";

    /// <summary>Последний снимок: его крошечная картинка видна перед словами.</summary>
    [ObservableProperty] private ItemModel? picture;

    public long ChatId { get; } = chatId;
    public virtual bool IsGroup => false;
}

/// <summary>Закрытая группа или канал.</summary>
public sealed partial class ArchiveRow(long chatId) : PlaceRow(chatId)
{
    /// <summary>С группой что-то не так, и вместо последнего сообщения видно, что именно.</summary>
    [ObservableProperty] private bool isTrouble;

    /// <summary>У группы есть запасная.</summary>
    [ObservableProperty] private bool isInsured;

    [ObservableProperty] private string insurance = "";

    public override bool IsGroup => true;
}

/// <summary>Категория. Пустой номер означает «без категории».</summary>
public sealed partial class CategoryRow(long chatId, string id) : PlaceRow(chatId)
{
    public string Id { get; } = id;
    public bool IsReal => Id.Length > 0;
}

/// <summary>Заголовок месяца между плитками.</summary>
public sealed partial class HeadingRow : ObservableObject
{
    [ObservableProperty] private string text = "";
}

/// <summary>Ряд плиток.</summary>
public sealed partial class TileRow : ObservableObject
{
    [ObservableProperty] private IReadOnlyList<ItemModel> items = [];
    [ObservableProperty] private int columns = 1;
    [ObservableProperty] private double pictureHeight = 120;
}
