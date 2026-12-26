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
        var scale = VisualTreeHelper.GetDpi(this).DpiScaleX;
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
        var fit = Math.Min(ActualWidth / player.Width, ActualHeight / player.Height);
        var size = new Size(player.Width * fit, player.Height * fit);
        return new Rect(new Point((ActualWidth - size.Width) / 2, (ActualHeight - size.Height) / 2), size);
    }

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
        drawing.DrawImage(frame, Place(player));
    }
}
