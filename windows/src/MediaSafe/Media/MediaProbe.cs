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
public sealed class MediaProbe : IMediaProbe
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
                ItemType.Video or ItemType.Audio => await Play(path, plain, stop).ConfigureAwait(false),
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

    private static async Task<MediaFacts> Play(string path, MediaFacts plain, CancellationToken stop)
    {
        using var player = new Playback(new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read), plain.Mime);
        using var patience = CancellationTokenSource.CreateLinkedTokenSource(stop);
        patience.CancelAfter(Patience);
        try
        {
            await player.Opened(patience.Token).ConfigureAwait(false);
            if (player.HasFailed) return plain;
            var facts = plain with { Seconds = Math.Round(player.Length.TotalSeconds, 2), Width = player.Width, Height = player.Height, Taken = await TakenAt(path).ConfigureAwait(false) };
            // В файле с расширением видео может оказаться один звук.
            if (facts is not { Type: ItemType.Video, Width: > 0, Height: > 0 }) return facts.Type == ItemType.Video && facts.Width == 0 ? facts with { Type = ItemType.Audio } : facts;
            var shrink = Math.Min(1, (double)ThumbSide / Math.Max(facts.Width, facts.Height));
            var (width, height) = (Math.Max(1, (int)Math.Round(facts.Width * shrink)), Math.Max(1, (int)Math.Round(facts.Height * shrink)));
            // Самое начало часто бывает чёрным.
            return facts with { Thumb = await player.Snapshot(TimeSpan.FromSeconds(Math.Min(1, player.Length.TotalSeconds / 5)), width, height, patience.Token).ConfigureAwait(false) is { } pixels
                ? Photos.ToJpeg(BitmapSource.Create(width, height, 96, 96, PixelFormats.Bgr32, null, pixels, width * 4), ThumbQuality) : [] };
        }
        catch (OperationCanceledException) when (!stop.IsCancellationRequested)
        {
            return plain;
        }
    }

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
