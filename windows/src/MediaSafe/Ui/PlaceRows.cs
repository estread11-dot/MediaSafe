using System.Windows.Media;
using CommunityToolkit.Mvvm.ComponentModel;

namespace MediaSafe.Ui;

/// <summary>Строка слева: группа, её категория или предложение добавить новую.</summary>
public abstract partial class PlaceRow(long chatId) : ObservableObject
{
    [ObservableProperty] private string title = "";
    [ObservableProperty] private string count = "";
    [ObservableProperty] private Emblem? emblem;

    public long ChatId { get; } = chatId;
}

/// <summary>Закрытая группа или канал.</summary>
public sealed partial class ArchiveRow(long chatId) : PlaceRow(chatId)
{
    [ObservableProperty] private string about = "";
    [ObservableProperty] private bool isTrouble;
    [ObservableProperty] private bool isExpanded;

    /// <summary>У группы есть запасная.</summary>
    [ObservableProperty] private bool isInsured;

    [ObservableProperty] private string insurance = "";

    /// <summary>Сколько файлов ещё не отправлено.</summary>
    [ObservableProperty] private string badge = "";
}

/// <summary>Категория. Пустой номер означает «без категории».</summary>
public sealed partial class CategoryRow(long chatId, string id) : PlaceRow(chatId)
{
    public string Id { get; } = id;
    public bool IsReal => Id.Length > 0;

    /// <summary>Цвет «пузырька», пока у категории нет своего значка.</summary>
    public Brush Fill { get; } = id.Length == 0 ? Glyphs.Plain : Glyphs.Circle(id);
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
