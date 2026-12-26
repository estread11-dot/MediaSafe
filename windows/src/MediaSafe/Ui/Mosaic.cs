using System.Windows;

namespace MediaSafe.Ui;

/// <summary>Раскладывает несколько снимков в один блок без пустот, как альбомы в Telegram.</summary>
public static class Mosaic
{
    /// <summary>Больше снимков в одном альбоме Telegram не показывает.</summary>
    public const int Most = 10;

    private const double Gap = 3, Lowest = 90;
    private const int MostInLine = 4, MostLines = 4;

    /// <summary>Места снимков и размер всего блока.</summary>
    public sealed record Layout(IReadOnlyList<Rect> Places, double Width, double Height);

    /// <param name="ratios">Ширина к высоте у каждого снимка.</param>
    /// <param name="width">Ширина блока.</param>
    public static Layout Lay(IReadOnlyList<double> ratios, double width) => ratios.Count == 1 ? One(ratios[0], width) : Many(ratios, width);

    /// <summary>Одиночный снимок показывается целиком, но не выше квадрата и не уже, чем нужно для времени под ним.</summary>
    private static Layout One(double ratio, double width)
    {
        var scale = Math.Min(width, width * ratio);
        var size = new Size(Math.Round(Math.Clamp(scale, 170, width)), Math.Round(Math.Clamp(scale / ratio, 100, width)));
        return new Layout([new Rect(size)], size.Width, size.Height);
    }

    private static Layout Many(IReadOnlyList<double> ratios, double width)
    {
        // Очень длинные снимки слегка обрезаются, иначе они сломали бы весь ряд.
        var wide = ratios.Average() > 1.1;
        var shapes = ratios.Select(ratio => wide ? Math.Clamp(ratio, 1, 2.75) : Math.Clamp(ratio, 0.667, 1)).ToArray();
        IReadOnlyList<int> best = [];
        var least = double.MaxValue;
        foreach (var lines in Splits(shapes.Length, MostLines))
        {
            var heights = Heights(lines);
            var badness = Math.Abs(heights.Sum() + Gap * (lines.Count - 1) - width * 4 / 3);
            // Низкие ряды и ряды, которые книзу редеют, смотрятся хуже.
            if (heights.Any(height => height < Lowest)) badness *= 1.5;
            if (lines.Zip(lines.Skip(1)).Any(pair => pair.First > pair.Second)) badness *= 1.5;
            if (badness < least) (best, least) = (lines, badness);
        }

        var places = new List<Rect>();
        var (top, next) = (0.0, 0);
        foreach (var (count, height) in best.Zip(Heights(best)))
        {
            var left = 0.0;
            for (var i = 0; i < count; i++, next++)
            {
                // Последний в ряду доходит ровно до края.
                var across = i == count - 1 ? width - left : Math.Round(shapes[next] * height);
                places.Add(new Rect(left, top, across, Math.Round(height)));
                left += across + Gap;
            }
            top += Math.Round(height) + Gap;
        }
        return new Layout(places, width, top - Gap);

        List<double> Heights(IReadOnlyList<int> lines)
        {
            var heights = new List<double>();
            var from = 0;
            foreach (var count in lines)
            {
                heights.Add((width - Gap * (count - 1)) / shapes.Skip(from).Take(count).Sum());
                from += count;
            }
            return heights;
        }
    }

    /// <summary>Все способы разбить снимки на ряды.</summary>
    private static IEnumerable<IReadOnlyList<int>> Splits(int count, int lines)
    {
        if (count == 0)
        {
            yield return [];
            yield break;
        }
        if (lines == 0) yield break;
        for (var first = 1; first <= Math.Min(count, MostInLine); first++)
            foreach (var rest in Splits(count - first, lines - 1)) yield return [first, .. rest];
    }
}
