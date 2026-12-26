using System.Windows;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace MediaSafe.Ui;

/// <summary>Снимок в просмотрщике: колесо приближает к месту под мышью, а приближённый снимок можно двигать.</summary>
public sealed class ZoomPicture : FrameworkElement
{
    private const double Most = 12, WheelStep = 1.25;

    public static readonly DependencyProperty SourceProperty = DependencyProperty.Register(nameof(Source), typeof(BitmapSource), typeof(ZoomPicture),
        new FrameworkPropertyMetadata(null, FrameworkPropertyMetadataOptions.AffectsRender, (place, change) => ((ZoomPicture)place).OnSource((BitmapSource?)change.OldValue, (BitmapSource?)change.NewValue)));

    /// <summary>Во сколько раз снимок больше, чем когда виден целиком.</summary>
    private double zoom = 1;
    private Vector shift;
    private Point? grabbed;

    public ZoomPicture() => ClipToBounds = true;

    public BitmapSource? Source
    {
        get => (BitmapSource?)GetValue(SourceProperty);
        set => SetValue(SourceProperty, value);
    }

    public bool IsZoomed => zoom > 1.001;

    /// <summary>Вместо миниатюры пришёл сам снимок: приближение не сбрасываем, он того же вида.</summary>
    private void OnSource(BitmapSource? old, BitmapSource? next)
    {
        var same = old is not null && next is not null && Math.Abs((double)old.PixelWidth / old.PixelHeight - (double)next.PixelWidth / next.PixelHeight) < 0.02;
        if (!same) Reset();
    }

    public void Reset()
    {
        (zoom, shift) = (1, default);
        Cursor = null;
        InvalidateVisual();
    }

    /// <summary>Место снимка, когда он виден целиком. Маленькие картинки не растягиваются.</summary>
    private Rect Whole(BitmapSource source)
    {
        var scale = VisualTreeHelper.GetDpi(this).DpiScaleX;
        var fit = Math.Min(Math.Min(ActualWidth / source.PixelWidth, ActualHeight / source.PixelHeight), source.PixelWidth < 500 && source.PixelHeight < 500 ? 1 / scale : double.MaxValue);
        var size = new Size(source.PixelWidth * fit, source.PixelHeight * fit);
        return new Rect(new Point((ActualWidth - size.Width) / 2, (ActualHeight - size.Height) / 2), size);
    }

    private Rect Place(BitmapSource source)
    {
        var whole = Whole(source);
        var size = new Size(whole.Width * zoom, whole.Height * zoom);
        return new Rect(new Point((ActualWidth - size.Width) / 2 + shift.X, (ActualHeight - size.Height) / 2 + shift.Y), size);
    }

    public void Zoom(double times, Point? around = null)
    {
        if (Source is not { } source) return;
        var next = Math.Clamp(zoom * times, 1, Most);
        var point = around ?? new Point(ActualWidth / 2, ActualHeight / 2);
        var place = Place(source);
        // Точка снимка под мышью остаётся под мышью.
        var share = new Vector((point.X - place.X) / place.Width, (point.Y - place.Y) / place.Height);
        zoom = next;
        var moved = Place(source);
        shift += new Vector(point.X - (moved.X + share.X * moved.Width), point.Y - (moved.Y + share.Y * moved.Height));
        Settle(source);
    }

    /// <summary>Край снимка не отходит от края окна, а то, что помещается, стоит посередине.</summary>
    private void Settle(BitmapSource source)
    {
        var whole = Whole(source);
        var (x, y) = (Math.Max(0, (whole.Width * zoom - ActualWidth) / 2), Math.Max(0, (whole.Height * zoom - ActualHeight) / 2));
        shift = new Vector(Math.Clamp(shift.X, -x, x), Math.Clamp(shift.Y, -y, y));
        Cursor = IsZoomed ? Cursors.SizeAll : null;
        InvalidateVisual();
    }

    protected override void OnMouseWheel(MouseWheelEventArgs e)
    {
        Zoom(e.Delta > 0 ? WheelStep : 1 / WheelStep, e.GetPosition(this));
        e.Handled = true;
    }

    protected override void OnMouseLeftButtonDown(MouseButtonEventArgs e)
    {
        if (Source is not { } source || !Place(source).Contains(e.GetPosition(this))) return;
        e.Handled = true;
        if (e.ClickCount == 2)
        {
            if (IsZoomed) Reset();
            else Zoom(Math.Clamp(source.PixelWidth / VisualTreeHelper.GetDpi(this).DpiScaleX / Whole(source).Width, 2, Most), e.GetPosition(this));
            return;
        }
        if (!IsZoomed) return;
        grabbed = e.GetPosition(this);
        CaptureMouse();
    }

    protected override void OnMouseMove(MouseEventArgs e)
    {
        if (grabbed is not { } from || Source is not { } source) return;
        var now = e.GetPosition(this);
        shift += now - from;
        grabbed = now;
        Settle(source);
    }

    protected override void OnMouseLeftButtonUp(MouseButtonEventArgs e)
    {
        grabbed = null;
        ReleaseMouseCapture();
    }

    protected override void OnRenderSizeChanged(SizeChangedInfo change)
    {
        base.OnRenderSizeChanged(change);
        if (Source is { } source) Settle(source);
    }

    protected override void OnRender(DrawingContext drawing)
    {
        drawing.DrawRectangle(Brushes.Transparent, null, new Rect(RenderSize));
        if (Source is not { } source) return;
        RenderOptions.SetBitmapScalingMode(this, BitmapScalingMode.HighQuality);
        drawing.DrawImage(source, Place(source));
    }
}
