using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using MediaSafe.Media;

namespace MediaSafe.Ui;

/// <summary>Показывает кадры плеера. Кадр сразу уменьшается до размера на экране, поэтому большое видео не тормозит.</summary>
public sealed class VideoPicture : FrameworkElement
{
    public static readonly DependencyProperty PlayerProperty = DependencyProperty.Register(nameof(Player), typeof(Playback), typeof(VideoPicture),
        new FrameworkPropertyMetadata(null, FrameworkPropertyMetadataOptions.AffectsRender, (place, change) => ((VideoPicture)place).OnPlayer((Playback?)change.OldValue, (Playback?)change.NewValue)));

    public static readonly DependencyProperty CoversProperty = DependencyProperty.Register(nameof(Covers), typeof(bool), typeof(VideoPicture),
        new FrameworkPropertyMetadata(false, FrameworkPropertyMetadataOptions.AffectsRender));

    /// <summary>Закрывать всё место, обрезая лишнее, как миниатюра. Иначе видео видно целиком, а вокруг него поля.</summary>
    public bool Covers
    {
        get => (bool)GetValue(CoversProperty);
        set => SetValue(CoversProperty, value);
    }

    private WriteableBitmap? frame;
    private int waiting;

    public Playback? Player
    {
        get => (Playback?)GetValue(PlayerProperty);
        set => SetValue(PlayerProperty, value);
    }

    private void OnPlayer(Playback? old, Playback? next)
    {
        if (old is not null) old.FrameReady -= OnFrame;
        frame = null;
        if (next is not null) next.FrameReady += OnFrame;
    }

    /// <summary>Кадры приходят из другого потока. Если окно не успевает, лишние пропускаются.</summary>
    private void OnFrame()
    {
        if (Interlocked.Exchange(ref waiting, 1) == 0) Dispatcher.BeginInvoke(DispatcherPriority.Render, Draw);
    }

    private void Draw()
    {
        Interlocked.Exchange(ref waiting, 0);
        if (Player is not { Width: > 0, Height: > 0 } player || !IsVisible) return;
        var scale = Sharpness.Of(this);
        var place = Place(player);
        var (width, height) = ((int)Math.Round(Math.Min(place.Width * scale, player.Width)), (int)Math.Round(Math.Min(place.Height * scale, player.Height)));
        if (width < 2 || height < 2) return;
        var isNew = frame is null || frame.PixelWidth != width || frame.PixelHeight != height;
        var target = isNew ? new WriteableBitmap(width, height, 96, 96, PixelFormats.Bgr32, null) : frame!;
        target.Lock();
        try
        {
            if (!player.CopyFrame(target.BackBuffer, target.BackBufferStride, width, height)) return;
            target.AddDirtyRect(new Int32Rect(0, 0, width, height));
        }
        finally
        {
            target.Unlock();
        }
        if (!isNew) return;
        frame = target;
        InvalidateVisual();
    }

    private Rect Place(Playback player)
    {
        var (across, down) = (ActualWidth / player.Width, ActualHeight / player.Height);
        var fit = Covers ? Math.Max(across, down) : Math.Min(across, down);
        var size = new Size(player.Width * fit, player.Height * fit);
        return new Rect(new Point((ActualWidth - size.Width) / 2, (ActualHeight - size.Height) / 2), size);
    }

    /// <summary>Попали в само видео, а не в поля вокруг него.</summary>
    public bool Holds(Point point) => Player is { Width: > 0, Height: > 0 } player && Place(player).Contains(point);

    protected override void OnRenderSizeChanged(SizeChangedInfo change)
    {
        base.OnRenderSizeChanged(change);
        // На паузе новых кадров нет, поэтому прежний рисуем в новом размере сами.
        OnFrame();
        InvalidateVisual();
    }

    protected override void OnRender(DrawingContext drawing)
    {
        drawing.DrawRectangle(Brushes.Transparent, null, new Rect(RenderSize));
        if (frame is null || Player is not { Width: > 0 } player) return;
        RenderOptions.SetBitmapScalingMode(this, BitmapScalingMode.HighQuality);
        if (Covers) drawing.PushClip(new RectangleGeometry(new Rect(RenderSize)));
        drawing.DrawImage(frame, Place(player));
        if (Covers) drawing.Pop();
    }
}
