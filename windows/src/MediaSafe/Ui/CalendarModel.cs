using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;

namespace MediaSafe.Ui;

/// <summary>Что добавили в этот день.</summary>
/// <param name="Count">Сколько материалов.</param>
/// <param name="Picture">Первый снимок дня, если он есть.</param>
public sealed record DayContent(int Count, ItemModel? Picture);

/// <summary>Клетка календаря. У пустых клеток до первого числа и после последнего номера нет.</summary>
public sealed record CalendarDay(DateTime Day, DayContent? Content, bool IsToday, bool IsChosen)
{
    public static CalendarDay Blank { get; } = new(default, null, false, false);

    public string Number => Day == default ? "" : Day.Day.ToString();
    public bool HasContent => Content is not null;
    public ItemModel? Picture => Content?.Picture;
    public string Hint => Content is null ? "" : $"{Words.Day(Day, DateTime.Today)}: {Words.Items(Content.Count)}";
}

/// <summary>Календарь: дни, когда что-то добавляли, выделены. Нажатие открывает ленту на этом дне.</summary>
public sealed partial class CalendarModel : DialogModel
{
    private readonly IReadOnlyDictionary<DateTime, DayContent> content;
    private readonly DateTime first, last, today;
    private readonly Action<DateTime> go;
    private DateTime chosen;

    /// <summary>Первое число показанного месяца.</summary>
    [ObservableProperty, NotifyPropertyChangedFor(nameof(Title), nameof(Days), nameof(HasPrevious), nameof(HasNext), nameof(HasPreviousYear), nameof(HasNextYear))] private DateTime month;

    /// <summary>День, который набрали руками.</summary>
    [ObservableProperty] private string typed = "";

    public CalendarModel(IReadOnlyDictionary<DateTime, DayContent> content, DateTime start, DateTime today, Action<DateTime> go)
    {
        (this.content, this.today, this.go, chosen) = (content, today, go, start);
        first = MonthOf(content.Keys.DefaultIfEmpty(today).Min());
        last = MonthOf(content.Keys.Append(today).Max());
        month = MonthOf(start);
    }

    public string Title => Words.MonthAndYear(Month);
    public bool HasPrevious => Month > first;
    public bool HasNext => Month < last;
    public bool HasPreviousYear => Month.AddYears(-1) >= first;
    public bool HasNextYear => Month.AddYears(1) <= last;

    /// <summary>Клетки по неделям, с понедельника.</summary>
    public IReadOnlyList<CalendarDay> Days
    {
        get
        {
            var before = ((int)Month.DayOfWeek + 6) % 7;
            var days = Enumerable.Repeat(CalendarDay.Blank, before)
                .Concat(Enumerable.Range(0, DateTime.DaysInMonth(Month.Year, Month.Month)).Select(i => Month.AddDays(i)).Select(day => new CalendarDay(day, content.GetValueOrDefault(day), day == today, day == chosen))).ToList();
            // Высота окошка от месяца к месяцу не меняется.
            return [.. days, .. Enumerable.Repeat(CalendarDay.Blank, 42 - days.Count)];
        }
    }

    [RelayCommand]
    private void Previous() => Turn(-1);

    [RelayCommand]
    private void Next() => Turn(1);

    [RelayCommand]
    private void PreviousYear() => Turn(-12);

    [RelayCommand]
    private void NextYear() => Turn(12);

    private void Turn(int months)
    {
        var next = Month.AddMonths(months);
        if (next >= first && next <= last) Month = next;
    }

    partial void OnTypedChanged(string value) => Error = "";

    [RelayCommand]
    private void Pick(CalendarDay day)
    {
        if (!day.HasContent) return;
        Close();
        go(day.Day);
    }

    /// <summary>Переходит к набранному дню. Если в него ничего не добавляли, показывает ближайшие дни, где что-то есть.</summary>
    [RelayCommand]
    private void Find()
    {
        if (Typed.Trim().Length == 0) return;
        if (Words.ParseDay(Typed, today) is not { } day)
        {
            Error = "Не понимаю эту дату. Напишите, например: 2 января 2027 или 2.01.2027.";
            return;
        }
        if (content.ContainsKey(day))
        {
            Close();
            go(day);
            return;
        }
        var before = content.Keys.Where(known => known < day).DefaultIfEmpty().Max();
        var after = content.Keys.Where(known => known > day).DefaultIfEmpty().Min();
        var near = new[] { before, after }.Where(known => known != default).ToList();
        Error = near.Count == 0 ? "Здесь пока ничего нет." : $"{Words.Day(day, today)} ничего не добавляли. Рядом: {string.Join(" и ", near.Select(known => Words.Day(known, today)))}.";
        if (near.Count == 0) return;
        chosen = near.MinBy(known => Math.Abs((known - day).Days));
        Month = MonthOf(chosen);
        OnPropertyChanged(nameof(Days));
    }

    private static DateTime MonthOf(DateTime day) => new(day.Year, day.Month, 1);
}
