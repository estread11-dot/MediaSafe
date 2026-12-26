using System.Collections.ObjectModel;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using CommunityToolkit.Mvvm.ComponentModel;
using MediaSafe.Vault;

namespace MediaSafe.Ui;

/// <summary>Логотип группы или категории вместе с названием. Он один и тот же слева в списке и в ленте.</summary>
public sealed partial class Emblem(Brush fill) : ObservableObject
{
    [ObservableProperty] private string name = "";

    /// <summary>Эмодзи или первая буква. Их видно, пока нет картинки.</summary>
    [ObservableProperty] private string sign = "";

    [ObservableProperty] private BitmapSource? picture;

    /// <summary>Картинку или эмодзи поставили сами, это не просто первая буква.</summary>
    [ObservableProperty] private bool isOwn;

    public Brush Fill { get; } = fill;
    public bool IsCategory { get; init; }

    /// <summary>Откуда взята картинка: по этой метке видно, что её сменили.</summary>
    internal string Source { get; set; } = "";
}

/// <summary>Строка ленты: дата или сообщение.</summary>
public abstract class FeedRow : ObservableObject
{
    /// <summary>День, когда материалы добавили.</summary>
    public DateTime Day { get; internal set; }
}

/// <summary>Дата посреди ленты.</summary>
public sealed partial class DayRow : FeedRow
{
    [ObservableProperty] private string text = "";

    public override string ToString() => Text;
}

/// <summary>Сообщение с материалом или с целым альбомом.</summary>
public abstract partial class MessageRow : FeedRow
{
    [ObservableProperty] private string time = "";
    [ObservableProperty] private Emblem? emblem;

    /// <summary>Над сообщением стоит название категории.</summary>
    [ObservableProperty] private bool showsName;

    /// <summary>Последнее в ряду подряд идущих: у него хвостик и логотип.</summary>
    [ObservableProperty] private bool isLast;

    [ObservableProperty] private ItemState state;

    /// <summary>Сюда только что перешли из поиска или календаря.</summary>
    [ObservableProperty] private bool isFound;

    public abstract IReadOnlyList<ItemModel> Items { get; }

    public override string ToString() => string.Join(", ", Items.Select(item => item.Name));

    /// <summary>В альбоме видно, что ушло ещё не всё.</summary>
    internal void Sum()
    {
        var worst = ItemState.Stored;
        foreach (var item in Items)
            if (item.State != ItemState.Stored) worst = worst == ItemState.Refused ? worst : item.State;
        State = worst;
    }
}

/// <summary>Снимок альбома и его место.</summary>
public sealed record PictureTile(ItemModel Item, Rect Place);

/// <summary>Фото и видео крупной картинкой, а несколько сразу — альбомом.</summary>
public sealed partial class PictureRow : MessageRow
{
    [ObservableProperty] private IReadOnlyList<PictureTile> tiles = [];
    [ObservableProperty] private double width, height;
    [ObservableProperty] private string caption = "";

    public override IReadOnlyList<ItemModel> Items => [.. Tiles.Select(tile => tile.Item)];

    internal void Show(IReadOnlyList<ItemModel> album, double most)
    {
        Caption = album[0].Comment;
        if (Tiles.Count == album.Count && mostWas == most && Tiles.Zip(album).All(pair => pair.First.Item == pair.Second && ratios[pair.Second.Id] == pair.Second.Ratio)) return;
        mostWas = most;
        ratios = album.ToDictionary(item => item.Id, item => item.Ratio);
        var layout = Mosaic.Lay([.. album.Select(item => item.Ratio)], most);
        (Width, Height) = (layout.Width, layout.Height);
        Tiles = [.. album.Zip(layout.Places, (item, place) => new PictureTile(item, place))];
    }

    private double mostWas;
    private Dictionary<string, double> ratios = [];
}

/// <summary>Звук или другой файл: кружок, название и размер.</summary>
public sealed class PlainRow(ItemModel item) : MessageRow
{
    public ItemModel Item { get; } = item;
    public override IReadOnlyList<ItemModel> Items { get; } = [item];
}

/// <summary>
/// Лента: материалы идут сообщениями, как в чате Telegram. Старое вверху, новое внизу, между днями стоит дата.
/// День здесь тот, когда материал добавили, а не когда он снят.
/// </summary>
public sealed class FeedModel
{
    /// <summary>Снимки, добавленные вместе, показываются альбомом.</summary>
    private static readonly TimeSpan AlbumGap = TimeSpan.FromSeconds(60);

    /// <summary>После такого перерыва сообщения стоят отдельно, и логотип у них свой.</summary>
    private static readonly TimeSpan SeriesGap = TimeSpan.FromMinutes(15);

    private const double Widest = 430, Narrowest = 240, Around = 150;

    private readonly Dictionary<DateTime, DayRow> days = [];
    private readonly Dictionary<string, MessageRow> messages = [];
    private double picture = Widest;

    public ObservableCollection<FeedRow> Rows { get; } = [];

    /// <summary>Лента сейчас изменится. Окно запоминает, стоит ли она в самом низу.</summary>
    public event Action? Changing;

    public event Action? Changed;

    /// <summary>Эту строку надо показать на экране.</summary>
    public event Action<FeedRow>? Revealed;

    /// <summary>Ширина ленты: в узком окне картинки меньше. Правда, если размер картинок изменился.</summary>
    public bool Fit(double width)
    {
        var next = Math.Round(Math.Clamp(width - Around, Narrowest, Widest));
        if (Math.Abs(next - picture) < 1) return false;
        picture = next;
        return true;
    }

    /// <param name="items">Материалы от старых к новым.</param>
    /// <param name="emblemOf">Логотип категории или группы, к которой относится материал.</param>
    /// <param name="named">Подписывать категории: лента показывает всю группу.</param>
    /// <param name="today">Сегодня.</param>
    public void Show(IReadOnlyList<ItemModel> items, Func<ItemModel, Emblem> emblemOf, bool named, DateTime today)
    {
        var rows = new List<FeedRow>();
        var alive = new HashSet<string>();
        MessageRow? last = null;
        for (var at = 0; at < items.Count;)
        {
            var first = items[at];
            var count = 1;
            while (count < Mosaic.Most && at + count < items.Count && AreTogether(first, items[at + count - 1], items[at + count])) count++;
            var row = RowOf(first);
            alive.Add(first.Id);
            if (row is PictureRow pictures) pictures.Show([.. items.Skip(at).Take(count)], picture);
            var end = items[at + count - 1];
            row.Day = first.Added.Date;
            row.Time = end.Added.ToString("HH:mm");
            row.Emblem = emblemOf(first);
            row.Sum();

            var goesOn = last is not null && last.Day == row.Day && last.Emblem == row.Emblem && first.Added - items[at - 1].Added < SeriesGap;
            if (last is not null) last.IsLast = !goesOn;
            if (last is null || last.Day != row.Day) rows.Add(DayOf(row.Day, today));
            row.ShowsName = named && !goesOn && row.Emblem.IsCategory;
            rows.Add(row);
            last = row;
            at += count;
        }
        if (last is not null) last.IsLast = true;
        foreach (var gone in messages.Keys.Where(id => !alive.Contains(id)).ToList()) messages.Remove(gone);

        if (Rows.SequenceEqual(rows)) return;
        Changing?.Invoke();
        Rows.Become(rows);
        Changed?.Invoke();
    }

    public void Clear()
    {
        Rows.Clear();
        days.Clear();
        messages.Clear();
    }

    /// <summary>Отметки об отправке у тех сообщений, где они могли измениться.</summary>
    public void Sum()
    {
        foreach (var row in messages.Values) row.Sum();
    }

    /// <summary>Показывает материал и подсвечивает его.</summary>
    public bool Reveal(string id)
    {
        if (Rows.OfType<MessageRow>().FirstOrDefault(row => row.Items.Any(item => item.Id == id)) is not { } found) return false;
        foreach (var row in Rows.OfType<MessageRow>()) row.IsFound = row == found;
        Revealed?.Invoke(found);
        return true;
    }

    /// <summary>Показывает день, а если в него ничего не добавляли, ближайший следующий. Null, если лента пуста.</summary>
    public DateTime? Reveal(DateTime day)
    {
        var found = Rows.OfType<DayRow>().FirstOrDefault(row => row.Day >= day) ?? Rows.OfType<DayRow>().LastOrDefault();
        if (found is null) return null;
        foreach (var row in Rows.OfType<MessageRow>()) row.IsFound = false;
        Revealed?.Invoke(found);
        return found.Day;
    }

    private static bool AreTogether(ItemModel first, ItemModel before, ItemModel next) =>
        first.IsVisual && next.IsVisual && first.ChatId == next.ChatId && first.Card.Category == next.Card.Category && first.Comment == next.Comment
        && next.Added - before.Added <= AlbumGap && first.Added.Date == next.Added.Date;

    private MessageRow RowOf(ItemModel first)
    {
        if (messages.TryGetValue(first.Id, out var known) && known is PictureRow == first.IsVisual) return known;
        return messages[first.Id] = first.IsVisual ? new PictureRow() : new PlainRow(first);
    }

    private DayRow DayOf(DateTime day, DateTime today)
    {
        if (!days.TryGetValue(day, out var row)) days[day] = row = new DayRow { Day = day };
        row.Text = Words.Day(day, today);
        return row;
    }
}
