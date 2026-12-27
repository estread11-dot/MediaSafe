using System.Runtime.InteropServices;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using MediaSafe.Storage;
using MediaSafe.Vault;
using Windows.Storage;

namespace MediaSafe.Media;

/// <summary>
/// Узнаёт о файле всё нужное для карточки и делает миниатюру. Обращается к самим средствам чтения Windows,
/// а не к Проводнику: тот оставил бы открытую миниатюру в своём кеше.
/// </summary>
/// <param name="how">Чем делать картинки для видео. Спрашивается перед каждым файлом.</param>
public sealed class MediaProbe(Func<VideoThumbs> how) : IMediaProbe
{
    /// <summary>Длинная сторона миниатюры. Хватает и для крупных плиток, и для экрана телефона.</summary>
    public const int ThumbSide = 480;

    private const int ThumbQuality = 82;
    private static readonly TimeSpan Patience = TimeSpan.FromSeconds(12);

    public async Task<MediaFacts> Look(string path, CancellationToken stop)
    {
        var (type, mime) = Kinds.Of(path);
        var plain = new MediaFacts { Type = type, Mime = mime };
        try
        {
            return type switch
            {
                ItemType.Photo => await Task.Run(() => LookAtPhoto(path, plain), stop).ConfigureAwait(false),
                ItemType.Video or ItemType.Audio => await Watch(path, plain, stop).ConfigureAwait(false),
                _ => plain,
            };
        }
        catch (Exception e) when (e is PhotoUnreadableException or COMException or InvalidOperationException && !stop.IsCancellationRequested)
        {
            // Файл всё равно попадёт в архив, просто без миниатюры.
            return plain;
        }
    }

    private static MediaFacts LookAtPhoto(string path, MediaFacts plain)
    {
        using var stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read);
        var about = Photos.Look(stream);
        var (width, height) = about.Upright;
        return plain with { Width = width, Height = height, Taken = about.Taken, Thumb = Photos.ToJpeg(Photos.Open(stream, ThumbSide), ThumbQuality) };
    }

    private async Task<MediaFacts> Watch(string path, MediaFacts plain, CancellationToken stop)
    {
        var byCard = how() == VideoThumbs.Card;
        var facts = byCard ? await Play(path, plain, stop).ConfigureAwait(false) : plain;
        // Видеокарта с этим видео не справилась. Процессор читает его иначе.
        if (!byCard || facts is { Type: ItemType.Video, Thumb.Length: 0 })
        {
            var other = await Read(path, plain, stop).ConfigureAwait(false);
            if (!byCard || other.Thumb.Length > 0) facts = other;
        }
        return facts with { Taken = await TakenAt(path).ConfigureAwait(false) };
    }

    /// <summary>Смотрит файл плеером Windows. Кадры он достаёт видеокартой.</summary>
    private static async Task<MediaFacts> Play(string path, MediaFacts plain, CancellationToken stop)
    {
        using var player = new Playback(new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read), plain.Mime);
        using var patience = CancellationTokenSource.CreateLinkedTokenSource(stop);
        patience.CancelAfter(Patience);
        try
        {
            await player.Opened(patience.Token).ConfigureAwait(false);
            if (player.HasFailed) return plain;
            var facts = About(plain, player.Length.TotalSeconds, player.Width, player.Height);
            if (facts.Type != ItemType.Video) return facts;
            var (width, height) = Small(facts);
            return facts with { Thumb = Picture(await player.Snapshot(Place(facts.Seconds), width, height, patience.Token).ConfigureAwait(false), width, height) };
        }
        catch (OperationCanceledException) when (!stop.IsCancellationRequested)
        {
            return plain;
        }
    }

    /// <summary>Смотрит файл одним процессором.</summary>
    private static async Task<MediaFacts> Read(string path, MediaFacts plain, CancellationToken stop)
    {
        using var stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read);
        try
        {
            // Затянувшееся чтение оборвётся само: файл под ним закроется.
            return await Task.Run(() => Read(stream, plain, stop), CancellationToken.None).WaitAsync(Patience, stop).ConfigureAwait(false);
        }
        catch (TimeoutException)
        {
            return plain;
        }
    }

    private static MediaFacts Read(Stream stream, MediaFacts plain, CancellationToken stop)
    {
        using var reader = MediaReader.Open(stream, plain.Mime);
        if (reader is null) return plain;
        var facts = About(plain, reader.Seconds, reader.Width, reader.Height);
        if (facts.Type != ItemType.Video) return facts;
        var (width, height) = Small(facts);
        // Если перемотали за единственный опорный кадр, дальше декодер не покажет ничего.
        return facts with { Thumb = Picture(reader.Frame(Place(facts.Seconds), width, height, stop) ?? reader.Frame(TimeSpan.Zero, width, height, stop), width, height) };
    }

    /// <summary>В файле с расширением видео может оказаться один звук.</summary>
    private static MediaFacts About(MediaFacts plain, double seconds, int width, int height) => plain with
    {
        Seconds = Math.Round(seconds, 2), Width = width, Height = height, Type = plain.Type == ItemType.Video && width == 0 ? ItemType.Audio : plain.Type,
    };

    private static (int Width, int Height) Small(MediaFacts facts)
    {
        var shrink = Math.Min(1, (double)ThumbSide / Math.Max(facts.Width, facts.Height));
        return (Math.Max(1, (int)Math.Round(facts.Width * shrink)), Math.Max(1, (int)Math.Round(facts.Height * shrink)));
    }

    /// <summary>Самое начало часто бывает чёрным.</summary>
    private static TimeSpan Place(double seconds) => TimeSpan.FromSeconds(Math.Min(1, seconds / 5));

    private static byte[] Picture(byte[]? pixels, int width, int height) =>
        pixels is null ? [] : Photos.ToJpeg(BitmapSource.Create(width, height, 96, 96, PixelFormats.Bgr32, null, pixels, width * 4), ThumbQuality);

    /// <summary>Когда снято видео: это записано в самом файле, а дата файла меняется при копировании.</summary>
    private static async Task<DateTimeOffset?> TakenAt(string path)
    {
        const string encoded = "System.Media.DateEncoded";
        try
        {
            var file = await StorageFile.GetFileFromPathAsync(path);
            var known = await file.Properties.RetrievePropertiesAsync([encoded]);
            return known.TryGetValue(encoded, out var value) && value is DateTimeOffset time && time.Year is > 1970 and < 2100 ? time : null;
        }
        catch (Exception e) when (e is COMException or IOException or UnauthorizedAccessException or ArgumentException)
        {
            ErrorLog.Write("Дата съёмки", e);
            return null;
        }
    }
}
