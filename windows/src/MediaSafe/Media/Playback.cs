using MediaSafe.Storage;
using Windows.Media.Core;
using Windows.Media.Playback;

namespace MediaSafe.Media;

public enum PlaybackState
{
    Opening,
    Playing,
    Paused,

    /// <summary>Ждёт данных из Telegram.</summary>
    Waiting,

    Ended,

    /// <summary>Windows не умеет играть такой файл, или он повреждён.</summary>
    Failed,
}

/// <summary>
/// Играет видео и звук из зашифрованного потока средствами самой Windows. Плеер просит данные кусками, а поток
/// расшифровывает и проверяет каждый кусок в памяти. Внешние проигрыватели и временные файлы не нужны.
/// </summary>
public sealed class Playback : IDisposable
{
    private readonly MediaPlayer player = new() { AutoPlay = false, IsVideoFrameServerEnabled = true, AudioCategory = MediaPlayerAudioCategory.Media };
    private readonly Stream stream;
    private readonly Lock gate = new();
    private VideoCanvas? canvas;
    private bool closed;
    private TimeSpan startAt;
    private double speed = 1;

    /// <param name="stream">Поток с перемоткой. Плеер закроет его сам.</param>
    /// <param name="mime">Вид файла: по нему Windows выбирает, чем его открывать.</param>
    public Playback(Stream stream, string mime)
    {
        this.stream = stream;
        // Кнопки на клавиатуре и экран блокировки не должны показывать, что именно играет.
        player.CommandManager.IsEnabled = false;
        player.MediaOpened += (_, _) =>
        {
            if (startAt > TimeSpan.Zero && startAt < Length) player.PlaybackSession.Position = startAt;
            // Скорость, выбранную до открытия, плеер забывает.
            player.PlaybackSession.PlaybackRate = speed;
            IsOpened = true;
            Changed?.Invoke();
        };
        player.MediaFailed += (_, failure) =>
        {
            Error = failure.ExtendedErrorCode?.Message ?? failure.Error.ToString();
            HasFailed = true;
            Changed?.Invoke();
        };
        player.MediaEnded += (_, _) =>
        {
            HasEnded = true;
            Changed?.Invoke();
        };
        player.PlaybackSession.PlaybackStateChanged += (_, _) => Changed?.Invoke();
        player.VideoFrameAvailable += (_, _) => FrameReady?.Invoke();
        player.Source = MediaSource.CreateFromStream(stream.AsRandomAccessStream(), mime);
    }

    /// <summary>Состояние стало другим. Приходит из другого потока.</summary>
    public event Action? Changed;

    /// <summary>Готов новый кадр. Приходит из другого потока.</summary>
    public event Action? FrameReady;

    public bool IsOpened { get; private set; }
    public bool HasFailed { get; private set; }
    public bool HasEnded { get; private set; }
    public string Error { get; private set; } = "";

    public PlaybackState State => HasFailed ? PlaybackState.Failed : !IsOpened ? PlaybackState.Opening : HasEnded ? PlaybackState.Ended : player.PlaybackSession.PlaybackState switch
    {
        MediaPlaybackState.Playing => PlaybackState.Playing,
        MediaPlaybackState.Opening or MediaPlaybackState.Buffering => PlaybackState.Waiting,
        _ => PlaybackState.Paused,
    };

    public TimeSpan Length => player.PlaybackSession.NaturalDuration;
    public int Width => (int)player.PlaybackSession.NaturalVideoWidth;
    public int Height => (int)player.PlaybackSession.NaturalVideoHeight;

    public TimeSpan Position
    {
        get => player.PlaybackSession.Position;
        set
        {
            HasEnded = false;
            player.PlaybackSession.Position = value < TimeSpan.Zero ? TimeSpan.Zero : value > Length ? Length : value;
        }
    }

    /// <summary>От нуля до единицы.</summary>
    public double Volume
    {
        get => player.Volume;
        set => player.Volume = Math.Clamp(value, 0, 1);
    }

    public bool IsMuted
    {
        get => player.IsMuted;
        set => player.IsMuted = value;
    }

    /// <summary>Играть по кругу. Тогда запись не заканчивается никогда.</summary>
    public bool IsLooping
    {
        get => player.IsLoopingEnabled;
        set => player.IsLoopingEnabled = value;
    }

    /// <summary>Единица — обычная скорость.</summary>
    public double Speed
    {
        get => speed;
        set => player.PlaybackSession.PlaybackRate = speed = value;
    }

    /// <summary>Начать не с начала. Говорить об этом надо до того, как запись откроется.</summary>
    public void StartAt(TimeSpan place) => startAt = place;

    public void Play()
    {
        if (HasEnded) Position = TimeSpan.Zero;
        player.Play();
    }

    public void Pause() => player.Pause();

    /// <summary>Ждёт, пока файл откроется или станет ясно, что он не открывается.</summary>
    public Task Opened(CancellationToken stop) => When(() => IsOpened || HasFailed, handler => Changed += handler, handler => Changed -= handler, stop);

    /// <summary>
    /// Кадр с этого места: по четыре байта на точку. Сразу после перемотки плеер может отдать пустой чёрный
    /// кадр, поэтому несколько раз смотрим, не появилось ли изображение. Null, если кадра нет совсем.
    /// </summary>
    public async Task<byte[]?> Snapshot(TimeSpan place, int width, int height, CancellationToken stop)
    {
        const int tries = 25;
        var pixels = new byte[width * height * 4];
        var taken = false;
        Position = place;
        for (var i = 0; i < tries && !HasFailed; i++)
        {
            await Task.Delay(i < 3 ? 25 : 60, stop).ConfigureAwait(false);
            if (Math.Abs((Position - place).TotalSeconds) > 0.5 || !Copy(pixels, width, height)) continue;
            taken = true;
            if (HasPicture(pixels)) return pixels;
        }
        // Бывает и по-настоящему тёмное видео.
        return taken ? pixels : null;
    }

    private unsafe bool Copy(byte[] pixels, int width, int height)
    {
        fixed (byte* start = pixels) return CopyFrame((nint)start, width * 4, width, height);
    }

    private static bool HasPicture(byte[] pixels)
    {
        for (var i = 0; i < pixels.Length; i += 4)
            if (pixels[i] > 24 || pixels[i + 1] > 24 || pixels[i + 2] > 24) return true;
        return false;
    }

    private static async Task When(Func<bool> ready, Action<Action> follow, Action<Action> leave, CancellationToken stop)
    {
        var found = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        void Check()
        {
            if (ready()) found.TrySetResult();
        }

        follow(Check);
        try
        {
            Check();
            await found.Task.WaitAsync(stop).ConfigureAwait(false);
        }
        finally
        {
            leave(Check);
        }
    }

    /// <summary>Кладёт текущий кадр в память окна, сразу уменьшая его до нужного размера.</summary>
    public bool CopyFrame(nint pixels, int stride, int width, int height)
    {
        lock (gate)
        {
            if (closed || width <= 0 || height <= 0) return false;
            try
            {
                if (canvas is null || canvas.Width != width || canvas.Height != height)
                {
                    canvas?.Dispose();
                    canvas = new VideoCanvas(width, height);
                }
                player.CopyFrameToVideoSurface(canvas.Surface);
                canvas.CopyTo(pixels, stride);
                return true;
            }
            catch (System.Runtime.InteropServices.COMException e)
            {
                // Видеокарту переключили или она отвалилась. Следующий кадр ляжет на новую поверхность.
                ErrorLog.Write("Кадр", e);
                canvas?.Dispose();
                canvas = null;
                return false;
            }
        }
    }

    public void Dispose()
    {
        lock (gate)
        {
            if (closed) return;
            closed = true;
            canvas?.Dispose();
        }
        // Сначала закрываем поток: плеер мог ждать данных из сети и не отпустил бы нас.
        stream.Dispose();
        var source = player.Source as MediaSource;
        player.Source = null;
        player.Dispose();
        source?.Dispose();
    }
}
