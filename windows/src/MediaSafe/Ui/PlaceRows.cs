using System.Windows.Media;
using CommunityToolkit.Mvvm.ComponentModel;

namespace MediaSafe.Ui;

/// <summary>Строка слева: группа, её категория или предложение добавить новую.</summary>
public abstract partial class PlaceRow(long chatId) : ObservableObject
{
    [ObservableProperty, NotifyPropertyChangedFor(nameof(Initial))] private string title = "";
    [ObservableProperty] private string count = "";

    public string Initial => Glyphs.Initial(Title);

    public long ChatId { get; } = chatId;
}

/// <summary>Закрытая группа или канал.</summary>
public sealed partial class ArchiveRow(long chatId) : PlaceRow(chatId)
{
    [ObservableProperty] private string about = "";
    [ObservableProperty] private bool isTrouble;
    [ObservableProperty] private bool isExpanded;

    /// <summary>Сколько файлов ещё не отправлено.</summary>
    [ObservableProperty] private string badge = "";

    public Brush Circle { get; } = Glyphs.Circle(chatId);
}

/// <summary>Категория. Пустой номер означает «без категории».</summary>
public sealed partial class CategoryRow(long chatId, string id) : PlaceRow(chatId)
{
    public string Id { get; } = id;
    public bool IsReal => Id.Length > 0;
    public Brush Circle { get; } = id.Length == 0 ? new SolidColorBrush(Color.FromRgb(0xA9, 0xB4, 0xBD)) : Glyphs.Circle(id);
}

public sealed class NewCategoryRow(long chatId) : PlaceRow(chatId);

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
