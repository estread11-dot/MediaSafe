using System.Windows.Media;
using System.Windows.Media.Imaging;
using MediaSafe.Vault;

namespace MediaSafe.Ui;

/// <summary>Значки по виду материала и цвета кружков.</summary>
public static class Glyphs
{
    /// <summary>Цвета кружков групп и категорий. Цвет закреплён за каждой, как в Telegram.</summary>
    private static readonly Brush[] Circles = [.. new[] { ("#FF9A7A", "#F4645C"), ("#FFC56E", "#F59A45"), ("#9BDB7C", "#4FBF67"), ("#5FE0D2", "#2BB8AB"), ("#74D3FB", "#2F9FEA") }.Select(pair => Fade(pair.Item1, pair.Item2))];

    /// <summary>Теми же цветами, но гуще, написаны названия над сообщениями: на белом светлые буквы не прочитать.</summary>
    private static readonly Brush[] Inks = [.. new[] { "#D9553B", "#CC7A16", "#3D9E54", "#2996AD", "#2A8AD0" }.Select(Solid)];

    private static readonly Brush PlainInk = Solid("#6C7883");

    public static Brush InkOf(Brush circle) => Array.IndexOf(Circles, circle) is >= 0 and var number ? Inks[number] : PlainInk;

    public static string Of(ItemType type) => type switch
    {
        ItemType.Photo => "\uE91B",
        ItemType.Video => "\uE714",
        ItemType.Audio => "\uE8D6",
        _ => "\uE8A5",
    };

    public static string Name(ItemType type) => type switch
    {
        ItemType.Photo => "Фото",
        ItemType.Video => "Видео",
        ItemType.Audio => "Звук",
        _ => "Файл",
    };

    public static Brush Circle(long id) => Circles[(int)(Math.Abs(id) % Circles.Length)];

    /// <summary>У материалов без категории кружок серый.</summary>
    public static Brush Plain { get; } = Fade("#B6C0C8", "#97A3AD");

    /// <summary>Номер категории случайный, а цвет по нему всегда один и тот же.</summary>
    public static Brush Circle(string id) => Circles[id.Sum(letter => letter) % Circles.Length];

    public static string Initial(string title) =>
        title.FirstOrDefault(char.IsLetterOrDigit) is var letter && letter == default ? "#" : char.ToUpper(letter).ToString();

    /// <summary>Крошечная картинка, которую Telegram присылает вместе с описанием группы.</summary>
    public static BitmapSource? FromBase64(string data)
    {
        try
        {
            return data.Length == 0 ? null : Media.Photos.Thumb(Convert.FromBase64String(data), 0);
        }
        catch (FormatException)
        {
            return null;
        }
    }

    private static SolidColorBrush Solid(string color)
    {
        var brush = new SolidColorBrush((Color)ColorConverter.ConvertFromString(color));
        brush.Freeze();
        return brush;
    }

    private static LinearGradientBrush Fade(string from, string to)
    {
        var brush = new LinearGradientBrush((Color)ColorConverter.ConvertFromString(from), (Color)ColorConverter.ConvertFromString(to), 90);
        brush.Freeze();
        return brush;
    }
}
