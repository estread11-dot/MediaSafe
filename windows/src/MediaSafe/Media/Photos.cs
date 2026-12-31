using System.Globalization;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace MediaSafe.Media;

/// <summary>Windows не умеет открывать такую картинку, или файл испорчен.</summary>
public sealed class PhotoUnreadableException(Exception reason) : Exception("Картинка не открывается", reason);

/// <summary>Читает картинки средствами Windows прямо из памяти и ставит их правильной стороной вверх.</summary>
public static class Photos
{
    /// <summary>Больше точек в память не берём: такая картинка заняла бы почти гигабайт.</summary>
    private const long MostPixels = 80_000_000;

    /// <summary>Размер и дата съёмки, без чтения самой картинки.</summary>
    public sealed record About(int Width, int Height, int Orientation, DateTimeOffset? Taken)
    {
        /// <summary>Камера лежала на боку: ширина и высота меняются местами.</summary>
        public bool IsTurned => Orientation is >= 5 and <= 8;

        public (int Width, int Height) Upright => IsTurned ? (Height, Width) : (Width, Height);
    }

    /// <exception cref="PhotoUnreadableException">Прочитать не вышло.</exception>
    public static About Look(Stream stream) => Guard(() =>
    {
        stream.Position = 0;
        var frame = BitmapDecoder.Create(stream, BitmapCreateOptions.DelayCreation | BitmapCreateOptions.IgnoreColorProfile, BitmapCacheOption.None).Frames[0];
        var notes = frame.Metadata as BitmapMetadata;
        var orientation = Ask(notes, "/app1/ifd/{ushort=274}", "/ifd/{ushort=274}") is ushort side and <= 8 ? side : 1;
        return new About(frame.PixelWidth, frame.PixelHeight, orientation, TakenAt(notes));
    });

    /// <param name="stream">Картинка. Поток с перемоткой.</param>
    /// <param name="fit">Уменьшить так, чтобы длинная сторона была не больше. Ноль — не уменьшать.</param>
    /// <exception cref="PhotoUnreadableException">Прочитать не вышло.</exception>
    public static BitmapSource Open(Stream stream, int fit = 0)
    {
        var about = Look(stream);
        var shrink = Math.Sqrt((double)about.Width * about.Height / MostPixels);
        if (fit == 0 && shrink > 1) fit = (int)(Math.Max(about.Width, about.Height) / shrink);
        return Guard(() =>
        {
            BitmapSource picture;
            try
            {
                picture = Decode(stream, about, fit, BitmapCreateOptions.None);
            }
            catch (Exception e) when (e is COMException or ArgumentException or OverflowException or NotSupportedException or FileFormatException)
            {
                // Бывает, что испорчен только цветовой профиль, а сама картинка цела.
                picture = Decode(stream, about, fit, BitmapCreateOptions.IgnoreColorProfile);
            }
            if (about.Orientation > 1) picture = new CachedBitmap(new TransformedBitmap(picture, Upright(about.Orientation)), BitmapCreateOptions.None, BitmapCacheOption.OnLoad);
            picture.Freeze();
            return picture;
        });
    }

    /// <summary>Прозрачное становится белым, как на бумаге.</summary>
    public static byte[] ToJpeg(BitmapSource picture, int quality)
    {
        var converted = new FormatConvertedBitmap(picture, PixelFormats.Pbgra32, null, 0);
        var (width, height) = (converted.PixelWidth, converted.PixelHeight);
        var pixels = new byte[width * height * 4];
        converted.CopyPixels(pixels, width * 4, 0);
        for (var i = 0; i < pixels.Length; i += 4)
        {
            var white = (byte)(255 - pixels[i + 3]);
            if (white == 0) continue;
            pixels[i] += white;
            pixels[i + 1] += white;
            pixels[i + 2] += white;
        }
        var encoder = new JpegBitmapEncoder { QualityLevel = quality };
        encoder.Frames.Add(BitmapFrame.Create(BitmapSource.Create(width, height, 96, 96, PixelFormats.Bgr32, null, pixels, width * 4)));
        using var result = new MemoryStream();
        encoder.Save(result);
        return result.ToArray();
    }

    /// <summary>Миниатюра, которую программа сделала сама. Null, если она испорчена.</summary>
    public static BitmapSource? Thumb(byte[] jpeg, int fit)
    {
        if (jpeg.Length == 0) return null;
        try
        {
            return Open(new MemoryStream(jpeg), fit);
        }
        catch (PhotoUnreadableException)
        {
            return null;
        }
    }

    /// <summary>
    /// Крошечная размытая копия. Растянутая, она закрывает место по бокам высокой картинки, а весит несколько килобайт.
    /// </summary>
    public static BitmapSource Blur(BitmapSource picture)
    {
        const int side = 48, radius = 3, turns = 3;
        var shrink = Math.Min(1, (double)side / Math.Max(picture.PixelWidth, picture.PixelHeight));
        var small = new FormatConvertedBitmap(new TransformedBitmap(picture, new ScaleTransform(shrink, shrink)), PixelFormats.Bgr32, null, 0);
        var (width, height) = (small.PixelWidth, small.PixelHeight);
        var pixels = new byte[width * height * 4];
        small.CopyPixels(pixels, width * 4, 0);
        for (var turn = 0; turn < turns; turn++) pixels = Smear(Smear(pixels, width, height, 4, width * 4), height, width, width * 4, 4);
        var blurred = BitmapSource.Create(width, height, 96, 96, PixelFormats.Bgr32, null, pixels, width * 4);
        blurred.Freeze();
        return blurred;

        // Каждая точка становится средней из соседних в своём ряду. За краем повторяется крайняя.
        static byte[] Smear(byte[] from, int length, int lines, int step, int nextLine)
        {
            var to = new byte[from.Length];
            for (var line = 0; line < lines; line++)
                for (var color = 0; color < 3; color++)
                {
                    var start = line * nextLine + color;
                    var sum = 0;
                    for (var near = -radius; near <= radius; near++) sum += from[start + Math.Clamp(near, 0, length - 1) * step];
                    for (var at = 0; at < length; at++)
                    {
                        to[start + at * step] = (byte)(sum / (radius * 2 + 1));
                        sum += from[start + Math.Min(at + radius + 1, length - 1) * step] - from[start + Math.Max(at - radius, 0) * step];
                    }
                }
            return to;
        }
    }

    private static BitmapImage Decode(Stream stream, About about, int fit, BitmapCreateOptions options)
    {
        stream.Position = 0;
        var image = new BitmapImage();
        image.BeginInit();
        image.CacheOption = BitmapCacheOption.OnLoad;
        image.CreateOptions = options;
        image.StreamSource = stream;
        if (fit > 0 && Math.Max(about.Width, about.Height) > fit)
        {
            if (about.Width >= about.Height) image.DecodePixelWidth = fit;
            else image.DecodePixelHeight = fit;
        }
        image.EndInit();
        image.Freeze();
        return image;
    }

    /// <summary>Как повернуть и отразить, чтобы верх оказался сверху. Номера такие же, как в EXIF.</summary>
    private static Transform Upright(int orientation) => orientation switch
    {
        2 => new ScaleTransform(-1, 1),
        3 => new RotateTransform(180),
        4 => new ScaleTransform(1, -1),
        5 => new MatrixTransform(0, 1, 1, 0, 0, 0),
        6 => new RotateTransform(90),
        7 => new MatrixTransform(0, -1, -1, 0, 0, 0),
        _ => new RotateTransform(270),
    };

    private static DateTimeOffset? TakenAt(BitmapMetadata? notes)
    {
        if (Ask(notes, "/app1/ifd/exif/{ushort=36867}", "/ifd/exif/{ushort=36867}") is not string text) return null;
        if (!DateTime.TryParseExact(text.Trim('\0', ' '), "yyyy:MM:dd HH:mm:ss", CultureInfo.InvariantCulture, DateTimeStyles.None, out var time) || time.Year < 1970) return null;
        var zone = Ask(notes, "/app1/ifd/exif/{ushort=36881}", "/ifd/exif/{ushort=36881}") as string;
        // Если пояс не записан, считаем, что снимали там же, где стоит этот компьютер.
        return zone is not null && TimeSpan.TryParse(zone.Trim('\0', ' ').TrimStart('+'), CultureInfo.InvariantCulture, out var shift) && shift.Duration() < TimeSpan.FromHours(15)
            ? new DateTimeOffset(time, shift) : new DateTimeOffset(time);
    }

    private static object? Ask(BitmapMetadata? notes, params ReadOnlySpan<string> queries)
    {
        if (notes is null) return null;
        foreach (var query in queries)
        {
            try
            {
                if (notes.GetQuery(query) is { } answer) return answer;
            }
            catch (Exception e) when (e is NotSupportedException or InvalidOperationException or ArgumentException or COMException or IOException)
            {
                // У этого вида картинок такой записи не бывает.
            }
        }
        return null;
    }

    private static T Guard<T>(Func<T> work)
    {
        try
        {
            return work();
        }
        catch (Exception e) when (e is NotSupportedException or FileFormatException or COMException or ArgumentException or OverflowException or OutOfMemoryException or InvalidOperationException && e is not ObjectDisposedException)
        {
            throw new PhotoUnreadableException(e);
        }
    }
}
