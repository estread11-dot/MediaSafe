using System.Diagnostics;
using System.Runtime.InteropServices;
using MediaSafe.Storage;
using Windows.Storage.Streams;
using WinRT;

namespace MediaSafe.Media;

/// <summary>
/// Смотрит видео и звук одним процессором: длина, размер и кадр для миниатюры. Видеокарта в этом не участвует,
/// поэтому загрузка сотен видео не зависит от её драйвера.
/// </summary>
internal sealed unsafe partial class MediaReader : IDisposable
{
    private const int FirstVideo = -4, WholeFile = -1;
    private const int HasError = 1, IsOver = 2;
    private const short SignedLong = 20;

    /// <summary>Виды несжатого кадра: первые четыре буквы их номера.</summary>
    private const uint Nv12 = 0x3231564E, P010 = 0x30313050, Yuy2 = 0x32595559;

    private const int Pq = 15, Hlg = 16;

    /// <summary>До нужного места декодер идёт от опорного кадра. Если это долго, сойдёт и кадр по дороге.</summary>
    private static readonly TimeSpan LongEnough = TimeSpan.FromSeconds(2);

    private static readonly Lazy<bool> IsStarted = new(() =>
    {
        const int version = 0x20070;
        try
        {
            return MFStartup(version, 0) >= 0;
        }
        catch (DllNotFoundException e)
        {
            // В выпусках Windows с буквой N этого нет.
            ErrorLog.Write("Чтение видео", e);
            return false;
        }
    });

    private nint reader;
    private bool isChosen;

    /// <summary>Длина в секундах. Ноль, если она неизвестна.</summary>
    public double Seconds { get; private init; }

    /// <summary>Размер кадра, когда он стоит правильно. Ноль, если видео в файле нет.</summary>
    public int Width { get; private init; }

    public int Height { get; private init; }

    /// <summary>На сколько градусов по часовой стрелке повернуть кадр, чтобы он встал правильно.</summary>
    private int Turn { get; init; }

    private bool IsHdr { get; init; }

    /// <summary>Null, если Windows не умеет читать такой файл или он повреждён.</summary>
    /// <param name="stream">Файл. Закрывает его тот, кто открыл, и только после этого объекта.</param>
    /// <param name="mime">Вид файла: по нему Windows выбирает, чем его читать.</param>
    public static MediaReader? Open(Stream stream, string mime)
    {
        if (!IsStarted.Value) return null;
        nint source = 0, bytes = 0, about = 0, wishes = 0, reader = 0, type = 0;
        try
        {
            source = MarshalInspectable<IRandomAccessStream>.FromManaged(stream.AsRandomAccessStream());
            if (MFCreateMFByteStreamOnStreamEx(source, out bytes) < 0) return null;
            var attributes = new Guid("2cd2d921-c447-44a7-a13c-4adabfc247e3");
            if (Marshal.QueryInterface(bytes, in attributes, out about) >= 0) Set(about, new("fc358289-3cb6-460c-a424-b6681260375a"), mime);
            if (MFCreateAttributes(out wishes, 2) < 0) return null;
            // Видеокартой не пользоваться, а если декодер отдаёт кадры необычного вида, перевести их в обычный.
            Set(wishes, new("aa456cfd-3943-4a1e-a77d-1838c0ea2e35"), 1);
            Set(wishes, new("0f81da2c-b537-4672-a8b2-a681b17307a3"), 1);
            if (MFCreateSourceReaderFromByteStream(bytes, wishes, out reader) < 0) return null;

            var known = new MediaReader { Seconds = LengthOf(reader) };
            if (((delegate* unmanaged[Stdcall]<nint, int, int, nint*, int>)Slot(reader, 5))(reader, FirstVideo, 0, &type) >= 0 && Pair(type, FrameSize) is var (width, height) && width > 0 && height > 0)
            {
                if (AreaOf(type) is { } area) (width, height) = (area.Width, area.Height);
                // Точки бывают не квадратными, например у старых камер.
                if (Pair(type, PixelShape) is var (wide, tall) && wide > 0 && tall > 0 && wide != tall)
                    (width, height) = wide > tall ? ((int)Math.Round((double)width * wide / tall), height) : (width, (int)Math.Round((double)height * tall / wide));
                var turn = Number(type, Rotation, 0);
                if (turn is 90 or 270) (width, height) = (height, width);
                known = new MediaReader { Seconds = known.Seconds, Width = width, Height = height, Turn = turn, IsHdr = Number(type, Transfer, 0) is Pq or Hlg };
            }
            (known.reader, reader) = (reader, 0);
            return known;
        }
        finally
        {
            Release(type, reader, wishes, about, bytes, source);
        }
    }

    /// <summary>Кадр с этого места: по четыре байта на точку, уже нужного размера. Null, если его не прочитать.</summary>
    public byte[]? Frame(TimeSpan place, int width, int height, CancellationToken stop)
    {
        if (Width == 0 || !isChosen && !(isChosen = Choose())) return null;
        var anywhere = Guid.Empty;
        var position = new Variant { Type = SignedLong, Value = place.Ticks };
        // Если перемотать нельзя, ищем с того места, где стоим.
        ((delegate* unmanaged[Stdcall]<nint, Guid*, Variant*, int>)Slot(reader, 8))(reader, &anywhere, &position);
        var clock = Stopwatch.GetTimestamp();
        nint best = 0;
        try
        {
            while (true)
            {
                stop.ThrowIfCancellationRequested();
                int flags;
                long time;
                nint sample = 0;
                if (((delegate* unmanaged[Stdcall]<nint, int, int, int*, int*, long*, nint*, int>)Slot(reader, 9))(reader, FirstVideo, 0, null, &flags, &time, &sample) < 0) break;
                if (sample != 0)
                {
                    Release(best);
                    best = sample;
                }
                if ((flags & (HasError | IsOver)) != 0 || sample != 0 && (time >= place.Ticks || Stopwatch.GetElapsedTime(clock) > LongEnough)) break;
            }
            return best == 0 ? null : Paint(best, width, height);
        }
        finally
        {
            Release(best);
        }
    }

    /// <summary>Договаривается с декодером, в каком виде он отдаёт кадры. Ложь, если такое видео без видеокарты не прочитать.</summary>
    private bool Choose()
    {
        foreach (var format in IsHdr ? new[] { P010, Nv12, Yuy2 } : [Nv12, P010, Yuy2])
        {
            if (MFCreateMediaType(out var wish) < 0) return false;
            try
            {
                Set(wish, MajorType, new Guid("73646976-0000-0010-8000-00aa00389b71"));
                Set(wish, Subtype, new Guid(format, 0, 0x10, 0x80, 0, 0, 0xaa, 0, 0x38, 0x9b, 0x71));
                if (((delegate* unmanaged[Stdcall]<nint, int, nint, nint, int>)Slot(reader, 7))(reader, FirstVideo, 0, wish) >= 0) return true;
            }
            finally
            {
                Release(wish);
            }
        }
        return false;
    }

    private byte[]? Paint(nint sample, int width, int height)
    {
        nint type = 0, buffer = 0;
        byte* data = null;
        try
        {
            if (((delegate* unmanaged[Stdcall]<nint, int, nint*, int>)Slot(reader, 6))(reader, FirstVideo, &type) < 0 || Pair(type, FrameSize) is not var (wide, tall) || wide <= 0 || tall <= 0) return null;
            int length;
            if (((delegate* unmanaged[Stdcall]<nint, nint*, int>)Slot(sample, 41))(sample, &buffer) < 0 || ((delegate* unmanaged[Stdcall]<nint, byte**, int*, int*, int>)Slot(buffer, 3))(buffer, &data, null, &length) < 0) return null;
            if (Layout.Of(Format(type), data, length, wide, tall, Number(type, Stride, 0)) is not { } layout) return null;

            // Сначала уменьшаем кадр таким, каким он снят, потом ставим его правильно.
            var isOnSide = Turn is 90 or 270;
            var (columns, rows) = isOnSide ? (height, width) : (width, height);
            var area = AreaOf(type) is { } seen && seen.X + (long)seen.Width <= wide && seen.Y + (long)seen.Height <= tall ? seen : new Area(0, 0, wide, tall);
            var colors = new Colors(Number(type, Matrix, 0), Number(type, Range, 0), Number(type, Transfer, 0), area.Height);
            var pixels = new byte[width * height * 4];
            for (var row = 0; row < rows; row++)
            {
                var (top, bottom) = Span(area.Y, area.Height, row, rows);
                for (var column = 0; column < columns; column++)
                {
                    var (left, right) = Span(area.X, area.Width, column, columns);
                    var (red, green, blue) = colors.Of(layout.Light(left, right, top, bottom), layout.Blueness(left, right, top, bottom), layout.Redness(left, right, top, bottom));
                    var (x, y) = Turn switch
                    {
                        90 => (rows - 1 - row, column),
                        180 => (columns - 1 - column, rows - 1 - row),
                        270 => (row, columns - 1 - column),
                        _ => (column, row),
                    };
                    var at = (y * width + x) * 4;
                    (pixels[at], pixels[at + 1], pixels[at + 2], pixels[at + 3]) = (blue, green, red, 255);
                }
            }
            return pixels;
        }
        finally
        {
            if (data != null) ((delegate* unmanaged[Stdcall]<nint, int>)Slot(buffer, 4))(buffer);
            Release(buffer, type);
        }

        static (int From, int To) Span(int start, int length, int index, int count)
        {
            var from = start + (int)((long)length * index / count);
            return (from, Math.Max(from + 1, start + (int)((long)length * (index + 1) / count)));
        }
    }

    public void Dispose()
    {
        Release(reader);
        reader = 0;
    }

    /// <summary>Как яркость и цвет лежат в памяти.</summary>
    private readonly record struct Layout(nint Lights, nint Tints, int Row, bool IsWide, bool IsPacked)
    {
        public static Layout? Of(uint format, byte* data, int length, int width, int height, int stride)
        {
            // Кадр занимает столько строк по высоте: одна часть — яркость и ещё половина — цвет.
            var row = stride > 0 ? stride : format == Yuy2 ? length / height : length / (height + (height + 1) / 2);
            var pair = (width + 1) / 2 * 2;
            var least = format switch { Nv12 => pair, P010 or Yuy2 => pair * 2, _ => int.MaxValue };
            // Читать за концом кадра нельзя, что бы ни было написано в самом файле.
            if (row < least || length < (long)row * (format == Yuy2 ? height : height + (height + 1) / 2)) return null;
            return new Layout((nint)data, format == Yuy2 ? (nint)data : (nint)(data + (long)row * height), row, format == P010, format == Yuy2);
        }

        public float Light(int left, int right, int top, int bottom) => IsPacked ? Mean(Lights, left, right, top, bottom, 2, 0) : Mean(Lights, left, right, top, bottom, 1, 0);

        public float Blueness(int left, int right, int top, int bottom) => Tint(left, right, top, bottom, 0);

        public float Redness(int left, int right, int top, int bottom) => Tint(left, right, top, bottom, 1);

        /// <summary>Цвет записан вдвое реже яркости.</summary>
        private float Tint(int left, int right, int top, int bottom, int which)
        {
            var (from, to) = (left / 2, Math.Max(left / 2 + 1, right / 2));
            return IsPacked ? Mean(Tints, from, to, top, bottom, 4, 1 + 2 * which) : Mean(Tints, from, to, top / 2, Math.Max(top / 2 + 1, bottom / 2), 2, which);
        }

        /// <summary>Среднее по прямоугольнику, от 0 до 255, какой бы точной ни была запись.</summary>
        private float Mean(nint plane, int left, int right, int top, int bottom, int step, int shift)
        {
            long sum = 0;
            for (var y = top; y < bottom; y++)
            {
                var line = (byte*)plane + (long)y * Row;
                if (IsWide)
                    for (var x = left; x < right; x++) sum += ((ushort*)line)[x * step + shift];
                else
                    for (var x = left; x < right; x++) sum += line[x * step + shift];
            }
            return (float)sum / ((right - left) * (bottom - top)) / (IsWide ? 256 : 1);
        }
    }

    /// <summary>Переводит яркость и цвет видео в обычные красный, зелёный и синий.</summary>
    private readonly struct Colors(int matrix, int range, int transfer, int height)
    {
        /// <summary>Яркость белого листа в HDR. Всё, что ярче, — блики, их сжимаем.</summary>
        private const double White = 203;

        private readonly (double Red, double Blue) share = matrix switch
        {
            2 => (0.299, 0.114),
            3 => (0.212, 0.087),
            4 or 5 => (0.2627, 0.0593),
            1 => (0.2126, 0.0722),
            _ => height > 576 ? (0.2126, 0.0722) : (0.299, 0.114),
        };

        public (byte Red, byte Green, byte Blue) Of(float light, float blueness, float redness)
        {
            var isFull = range == 1;
            var y = isFull ? light / 255.0 : (light - 16) / 219.0;
            var scale = isFull ? 255.0 : 224.0;
            var red = y + 2 * (1 - share.Red) * (redness - 128) / scale;
            var blue = y + 2 * (1 - share.Blue) * (blueness - 128) / scale;
            var green = (y - share.Red * red - share.Blue * blue) / (1 - share.Red - share.Blue);
            if (transfer is Pq or Hlg) (red, green, blue) = Calm(red, green, blue);
            return (Byte(red), Byte(green), Byte(blue));
        }

        /// <summary>HDR для обычной картинки: яркости становятся настоящими, блики сжимаются, цвета переходят в обычный набор.</summary>
        private (double, double, double) Calm(double red, double green, double blue)
        {
            (red, green, blue) = transfer == Pq ? (FromPq(red), FromPq(green), FromPq(blue)) : (FromHlg(red), FromHlg(green), FromHlg(blue));
            if (transfer == Hlg)
            {
                var glow = 1000 * Math.Pow(0.2627 * red + 0.678 * green + 0.0593 * blue, 0.2);
                (red, green, blue) = (red * glow, green * glow, blue * glow);
            }
            return (Ease(1.6605 * red - 0.5876 * green - 0.0728 * blue), Ease(-0.1246 * red + 1.1329 * green - 0.0083 * blue), Ease(-0.0182 * red - 0.1006 * green + 1.1187 * blue));
        }

        private static double Ease(double nits)
        {
            const double knee = 0.6;
            var level = Math.Max(0, nits / White);
            if (level > knee) level = knee + (1 - knee) * (1 - Math.Exp(-(level - knee) / (1 - knee)));
            return Math.Pow(level, 1 / 2.2);
        }

        private static double FromPq(double value)
        {
            var power = Math.Pow(Math.Clamp(value, 0, 1), 1 / 78.84375);
            return 10000 * Math.Pow(Math.Max(0, power - 0.8359375) / (18.8515625 - 18.6875 * power), 1 / 0.1593017578125);
        }

        private static double FromHlg(double value)
        {
            value = Math.Clamp(value, 0, 1);
            return value <= 0.5 ? value * value / 3 : (Math.Exp((value - 0.55991073) / 0.17883277) + 0.28466892) / 12;
        }

        private static byte Byte(double value) => (byte)Math.Clamp(value * 255 + 0.5, 0, 255);
    }

    private readonly record struct Area(int X, int Y, int Width, int Height);

    private static readonly Guid MajorType = new("48eba18e-f8c9-4687-bf11-0a74c9f96a8f"), Subtype = new("f7e34c9a-42e8-4714-b74b-cb29d72c35e5");
    private static readonly Guid FrameSize = new("1652c33d-d6b2-4012-b834-72030849a37d"), PixelShape = new("c6376a1e-8d0a-4027-be45-6d9a0ad39bb6");
    private static readonly Guid Rotation = new("c380465d-2271-428c-9b83-ecea3b4a85c1"), Stride = new("644b4e48-1e02-4516-b0eb-c01ca9d49ac6");
    private static readonly Guid Matrix = new("3e23d450-2c75-4d25-a00e-b91670d12327"), Range = new("c21b8ee5-b956-4071-8daf-325edf5cab11");
    private static readonly Guid Transfer = new("5fb0fce9-be5c-4935-a811-ec838f8eed93"), Aperture = new("d7388766-18fe-48c6-a177-ee894867c8c4");

    /// <summary>Метод объекта Windows по его номеру в таблице.</summary>
    private static nint Slot(nint item, int number) => (*(nint**)item)[number];

    private static int Number(nint item, Guid key, int otherwise)
    {
        int value;
        return ((delegate* unmanaged[Stdcall]<nint, Guid*, int*, int>)Slot(item, 7))(item, &key, &value) >= 0 ? value : otherwise;
    }

    private static (int High, int Low)? Pair(nint item, Guid key)
    {
        ulong value;
        return ((delegate* unmanaged[Stdcall]<nint, Guid*, ulong*, int>)Slot(item, 8))(item, &key, &value) >= 0 ? ((int)(value >> 32), (int)value) : null;
    }

    private static uint Format(nint type)
    {
        Guid value;
        var key = Subtype;
        return ((delegate* unmanaged[Stdcall]<nint, Guid*, Guid*, int>)Slot(type, 10))(type, &key, &value) >= 0 ? *(uint*)&value : 0;
    }

    /// <summary>Видимая часть кадра: по краям у него бывают лишние точки.</summary>
    private static Area? AreaOf(nint type)
    {
        var words = stackalloc short[8];
        var key = Aperture;
        if (((delegate* unmanaged[Stdcall]<nint, Guid*, void*, int, int*, int>)Slot(type, 15))(type, &key, words, 16, null) < 0) return null;
        // Дробная часть, целая часть — для каждой из сторон, потом ширина и высота.
        var area = new Area(words[1], words[3], *(int*)(words + 4), *(int*)(words + 6));
        return area is { X: >= 0, Y: >= 0, Width: > 0, Height: > 0 } ? area : null;
    }

    private static double LengthOf(nint reader)
    {
        var key = new Guid("6c990d33-bb8e-477a-8598-0d5d96fcd88a");
        Variant value;
        return ((delegate* unmanaged[Stdcall]<nint, int, Guid*, Variant*, int>)Slot(reader, 12))(reader, WholeFile, &key, &value) >= 0 ? new TimeSpan(value.Value).TotalSeconds : 0;
    }

    private static void Set(nint item, Guid key, int value) => ((delegate* unmanaged[Stdcall]<nint, Guid*, int, int>)Slot(item, 21))(item, &key, value);

    private static void Set(nint item, Guid key, Guid value) => ((delegate* unmanaged[Stdcall]<nint, Guid*, Guid*, int>)Slot(item, 24))(item, &key, &value);

    private static void Set(nint item, Guid key, string value)
    {
        fixed (char* text = value) ((delegate* unmanaged[Stdcall]<nint, Guid*, char*, int>)Slot(item, 25))(item, &key, text);
    }

    private static void Release(params ReadOnlySpan<nint> items)
    {
        foreach (var item in items)
            if (item != 0) Marshal.Release(item);
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct Variant
    {
        public short Type, Spare1, Spare2, Spare3;
        public long Value, Rest;
    }

    [LibraryImport("mfplat")]
    private static partial int MFStartup(int version, int flags);

    [LibraryImport("mfplat")]
    private static partial int MFCreateAttributes(out nint attributes, int size);

    [LibraryImport("mfplat")]
    private static partial int MFCreateMediaType(out nint type);

    [LibraryImport("mfplat")]
    private static partial int MFCreateMFByteStreamOnStreamEx(nint stream, out nint bytes);

    [LibraryImport("mfreadwrite")]
    private static partial int MFCreateSourceReaderFromByteStream(nint bytes, nint attributes, out nint reader);
}
