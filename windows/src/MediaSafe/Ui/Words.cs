using System.Globalization;

namespace MediaSafe.Ui;

/// <summary>Числа, размеры и время по-русски.</summary>
public static class Words
{
    private static readonly CultureInfo Russian = CultureInfo.GetCultureInfo("ru-RU");

    /// <summary>Правильное окончание: 1 файл, 2 файла, 5 файлов.</summary>
    public static string Form(long number, string one, string few, string many)
    {
        var tail = Math.Abs(number) % 100;
        if (tail is >= 11 and <= 14) return many;
        return (tail % 10) switch
        {
            1 => one,
            >= 2 and <= 4 => few,
            _ => many,
        };
    }

    public static string Count(long number, string one, string few, string many) => $"{number.ToString("N0", Russian)} {Form(number, one, few, many)}";
    public static string Files(long number) => Count(number, "файл", "файла", "файлов");
    public static string Items(long number) => Count(number, "материал", "материала", "материалов");
    public static string Members(long number) => Count(number, "участник", "участника", "участников");

    public static string Size(long bytes)
    {
        if (bytes < 1024) return $"{bytes} Б";
        string[] units = ["КБ", "МБ", "ГБ", "ТБ"];
        var value = bytes / 1024.0;
        var unit = 0;
        while (value >= 1000 && unit < units.Length - 1)
        {
            value /= 1024;
            unit++;
        }
        return value.ToString(value >= 100 || unit == 0 ? "0" : "0.#", Russian) + " " + units[unit];
    }

    /// <summary>Через сколько Telegram сотрёт сообщение.</summary>
    public static string After(int seconds) => (seconds / 86400) switch
    {
        0 => "через несколько часов",
        1 => "через день",
        7 => "через неделю",
        30 or 31 => "через месяц",
        365 or 366 => "через год",
        var days => "через " + Count(days, "день", "дня", "дней"),
    };

    /// <summary>Сколько ждать: «минуту», «5 мин», «2 ч».</summary>
    public static string Wait(TimeSpan span) => span switch
    {
        { TotalSeconds: <= 60 } => "минуту",
        { TotalHours: < 1 } => $"{(int)Math.Ceiling(span.TotalMinutes)} мин",
        _ => $"{(int)Math.Ceiling(span.TotalHours)} ч",
    };

    public static string When(DateTimeOffset moment, DateTimeOffset now)
    {
        var (day, today) = (moment.ToLocalTime().Date, now.ToLocalTime().Date);
        var time = moment.ToLocalTime().ToString("HH:mm", Russian);
        if (day == today) return $"сегодня, {time}";
        if (day == today.AddDays(-1)) return $"вчера, {time}";
        return moment.ToLocalTime().ToString(day.Year == today.Year ? "d MMMM, HH:mm" : "d MMMM yyyy, HH:mm", Russian);
    }

    /// <summary>Заголовок над плитками: «Декабрь», а для прошлых лет ещё и год.</summary>
    public static string Month(DateTime day, DateTime today)
    {
        var name = Russian.DateTimeFormat.GetMonthName(day.Month);
        name = char.ToUpper(name[0], Russian) + name[1..];
        return day.Year == today.Year ? name : $"{name} {day.Year}";
    }

    /// <summary>Дата в списке: «26.12.2026».</summary>
    public static string Date(DateTimeOffset moment) => moment.ToLocalTime().ToString("dd.MM.yyyy", Russian);

    /// <summary>Дата в поле ввода.</summary>
    public static string Typed(DateTimeOffset moment) => moment.ToLocalTime().ToString("dd.MM.yyyy HH:mm", Russian);

    /// <summary>Понимает «26.12.2026», «26.12.2026 15:30» и то же самое с двумя цифрами года.</summary>
    public static DateTimeOffset? ParseDate(string text) =>
        DateTime.TryParseExact(text.Trim().Replace(',', ' ').Replace("  ", " "), ["d.M.yyyy H:mm", "d.M.yyyy", "d.M.yy H:mm", "d.M.yy", "d.M.yyyy H.mm"], Russian, DateTimeStyles.None, out var time) && time.Year is >= 1826 and <= 2200
            ? new DateTimeOffset(time) : null;

    /// <summary>Длительность: «0:15», «1:02:03».</summary>
    public static string Length(double seconds) => TimeSpan.FromSeconds(Math.Max(0, Math.Floor(seconds))).ToString(seconds >= 3600 ? @"h\:mm\:ss" : @"m\:ss");

    /// <summary>Всё, чем человек мог бы назвать дату в поиске: «26.12.2026», «26 декабря 2026», «декабрь».</summary>
    public static string Spoken(DateTimeOffset moment, DateTime today)
    {
        var day = moment.ToLocalTime();
        var near = (today - day.Date).Days switch
        {
            0 => " сегодня",
            1 => " вчера",
            _ => "",
        };
        return day.ToString("dd.MM.yyyy dd.MM.yy d MMMM yyyy ", Russian) + Russian.DateTimeFormat.GetMonthName(day.Month) + near;
    }

    /// <summary>Несколько имён через запятую, а про остальные — сколько их.</summary>
    public static string Some(IReadOnlyCollection<string> names, int show = 3)
    {
        var shown = string.Join(", ", names.Take(show).Select(name => $"«{name}»"));
        return names.Count > show ? $"{shown} и ещё {names.Count - show}" : shown;
    }

    /// <summary>Буквы для поиска: строчные, а «ё» такая же, как «е».</summary>
    public static string Plain(string text) => text.ToLower(Russian).Replace('ё', 'е');
}
