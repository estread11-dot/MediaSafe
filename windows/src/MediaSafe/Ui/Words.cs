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
    public static string Photos(long number) => Count(number, "фотография", "фотографии", "фотографий");
    public static string Videos(long number) => Count(number, "видео", "видео", "видео");
    public static string Songs(long number) => Count(number, "аудиофайл", "аудиофайла", "аудиофайлов");
    public static string Notes(long number) => Count(number, "сообщение", "сообщения", "сообщений");
    public static string Links(long number) => Count(number, "ссылка", "ссылки", "ссылок");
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

    /// <summary>Когда было последнее сообщение, коротко, как в списке чатов: сегодня время, на этой неделе день недели, раньше дата.</summary>
    public static string Moment(DateTime moment, DateTime today) => (today - moment.Date).Days switch
    {
        <= 0 => moment.ToString("HH:mm", Russian),
        < 7 => Russian.DateTimeFormat.GetAbbreviatedDayName(moment.DayOfWeek),
        _ => moment.ToString("dd.MM.yy", Russian),
    };

    /// <summary>Число для кружка: «37», «1,2K».</summary>
    public static string Badge(long number) => number < 1000 ? number.ToString(Russian) : number < 100_000 ? (Math.Floor(number / 100.0) / 10).ToString("0.#", Russian) + "K" : number / 1000 + "K";

    /// <summary>Дата в ленте: «26 декабря», а для прошлых лет ещё и год.</summary>
    public static string Day(DateTime day, DateTime today) => day.ToString(day.Year == today.Year ? "d MMMM" : "d MMMM yyyy", Russian);

    /// <summary>
    /// Понимает день, как бы его ни написали: «2 января», «2 января 2027», «2.01», «02.01.2027». Год без
    /// указания — тот, в котором этот день был в последний раз.
    /// </summary>
    public static DateTime? ParseDay(string text, DateTime today) => ParseDay(text, today, out _);

    /// <param name="text">Что написали.</param>
    /// <param name="today">Сегодня.</param>
    /// <param name="anyYear">Год не назвали.</param>
    public static DateTime? ParseDay(string text, DateTime today, out bool anyYear)
    {
        anyYear = false;
        text = Plain(text).Trim().TrimEnd('.').Replace(" года", "").Replace(" г.", "").Replace(" г", "");
        if (DateTime.TryParseExact(text, ["d.M.yyyy", "d.M.yy", "d MMMM yyyy", "yyyy-M-d"], Russian, DateTimeStyles.AllowInnerWhite, out var whole)) return whole;
        // Високосный год взят, чтобы понималось и «29 февраля».
        if (!DateTime.TryParseExact(text + " 2000", ["d.M yyyy", "d MMMM yyyy"], Russian, DateTimeStyles.AllowInnerWhite, out var day)) return null;
        anyYear = true;
        for (var year = today.Year; year > today.Year - 5; year--)
            if (day.Day <= DateTime.DaysInMonth(year, day.Month) && new DateTime(year, day.Month, day.Day) is var past && past <= today) return past;
        return null;
    }

    /// <summary>Заголовок над плитками: «Декабрь», а для прошлых лет ещё и год.</summary>
    public static string Month(DateTime day, DateTime today) => day.Year == today.Year ? Named(day.Month) : MonthAndYear(day);

    public static string MonthAndYear(DateTime day) => $"{Named(day.Month)} {day.Year}";

    private static string Named(int month) => Russian.DateTimeFormat.GetMonthName(month) is var name ? char.ToUpper(name[0], Russian) + name[1..] : "";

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
