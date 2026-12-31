using System.Collections.ObjectModel;
using System.Globalization;
using CommunityToolkit.Mvvm.ComponentModel;
using MediaSafe.Storage;

namespace MediaSafe.Ui;

/// <summary>
/// Галерея в сведениях справа, как в профиле Telegram: материалы одного вида из открытой группы или категории.
/// Фото и видео лежат плитками по месяцам, остальное строками.
/// </summary>
public sealed partial class GalleryModel : ObservableObject
{
    /// <summary>Мельче плитки не бывают. Поля и промежутки те же, что в Telegram Desktop.</summary>
    private const double Smallest = 90, Gap = 2, Around = 6;

    private static readonly StringComparer ByName = StringComparer.Create(CultureInfo.GetCultureInfo("ru-RU"), CompareOptions.IgnoreCase | CompareOptions.NumericOrdering);

    private readonly Dictionary<string, HeadingRow> headings = [];

    /// <summary>Откуда и в каком виде то, что сейчас на экране.</summary>
    private (object? Place, Section Kind, SortBy Sort, bool IsBackwards, bool AsList, int Across) laid;

    /// <summary>Что показано. All значит, что галерея закрыта и в панели видны сами сведения.</summary>
    [ObservableProperty, NotifyPropertyChangedFor(nameof(IsOpen), nameof(CanTile))] private Section kind;

    [ObservableProperty] private string title = "";

    /// <summary>Сторона плитки.</summary>
    [ObservableProperty] private double side = 95;

    /// <summary>Плиток в ряду.</summary>
    [ObservableProperty] private int across = 4;

    public bool IsOpen => Kind != Section.All;

    /// <summary>У музыки, файлов и сообщений картинок нет, они всегда идут строками.</summary>
    public bool CanTile => Kind is Section.Photos or Section.Videos;

    /// <summary>Материалы в том порядке, в котором они лежат на экране.</summary>
    public IReadOnlyList<ItemModel> Items { get; private set; } = [];

    /// <summary>Заголовки месяцев и под ними ряды плиток или строки.</summary>
    public ObservableCollection<object> Rows { get; } = new LongList<object>();

    /// <summary>Сколько плиток встанет в ряд. Правда, если ряды надо разложить заново.</summary>
    internal bool Fit(double width)
    {
        var fits = Math.Max(1, (int)((width - Around + Gap) / (Smallest + Gap)));
        var isOther = fits != Across;
        (Across, Side) = (fits, Math.Floor((width - Around - Gap * (fits - 1)) / fits));
        return isOther && IsOpen;
    }

    /// <param name="found">Материалы этого вида, в любом порядке.</param>
    /// <param name="place">Из какой они группы или категории.</param>
    /// <param name="sort">По дате съёмки, названию или размеру.</param>
    /// <param name="backwards">Тот же порядок с конца.</param>
    /// <param name="asList">Строками, даже если есть картинки.</param>
    /// <param name="today">Сегодня.</param>
    internal void Show(IReadOnlyList<ItemModel> found, object? place, SortBy sort, bool backwards, bool asList, DateTime today)
    {
        Items = Sorted(found, sort, backwards);
        Title = Kind switch
        {
            Section.Photos => "Фотографии",
            Section.Videos => "Видео",
            Section.Music => "Аудиофайлы",
            Section.Links => "Ссылки",
            Section.Notes => "Сообщения",
            _ => "Файлы",
        };
        var rows = Lay(CanTile && !asList, sort is SortBy.Date or SortBy.Type, today);
        var now = (place, Kind, sort, backwards, asList, Across);
        // Другое содержимое строится с чистого листа. Иначе список помнит высоту прежних строк и встаёт чуть ниже верха.
        if (now != laid) ((LongList<object>)Rows).Replace(rows);
        else Rows.Become(rows);
        laid = now;
    }

    internal void Clear()
    {
        Kind = Section.All;
        (Items, Title, laid) = ([], "", default);
        Rows.Clear();
    }

    private static List<ItemModel> Sorted(IReadOnlyList<ItemModel> found, SortBy sort, bool backwards)
    {
        var order = sort switch
        {
            SortBy.Name => found.OrderBy(item => item.Title, ByName),
            SortBy.Size => found.OrderByDescending(item => item.Card.Size),
            _ => found.OrderByDescending(item => item.Card.Created),
        };
        var list = order.ThenBy(item => item.Id, StringComparer.Ordinal).ToList();
        if (backwards) list.Reverse();
        return list;
    }

    /// <summary>Ряды, которые уже есть на экране, меняют содержимое, а не заменяются: так прокрутка остаётся на месте.</summary>
    private List<object> Lay(bool inTiles, bool byMonths, DateTime today)
    {
        var rows = new List<object>();
        var tiles = Rows.OfType<TileRow>().ToList();
        var used = 0;
        string? month = null;
        var row = new List<ItemModel>();
        foreach (var item in Items)
        {
            var text = byMonths ? Words.Month(item.Card.Created.ToLocalTime().DateTime, today) : "";
            if (text != month || row.Count == Across) Flush();
            if (text != month && text.Length > 0) rows.Add(headings.TryGetValue(text, out var heading) ? heading : headings[text] = new HeadingRow { Text = text });
            month = text;
            if (inTiles) row.Add(item);
            else if (Kind == Section.Links) rows.AddRange(item.Links);
            else rows.Add(item);
        }
        Flush();
        return rows;

        void Flush()
        {
            if (row.Count == 0) return;
            var line = used < tiles.Count ? tiles[used] : new TileRow();
            used++;
            if (!line.Items.SequenceEqual(row)) line.Items = [.. row];
            rows.Add(line);
            row.Clear();
        }
    }
}
