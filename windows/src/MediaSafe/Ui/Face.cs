using System.Globalization;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace MediaSafe.Ui;

/// <summary>Круглый логотип группы или категории: картинка, эмодзи или первая буква на цветном кружке.</summary>
public sealed class Face : FrameworkElement
{
    private static readonly Typeface Letters = new(new FontFamily("pack://application:,,,/MediaSafe;component/Assets/Fonts/#Open Sans, Segoe UI Emoji"), FontStyles.Normal, FontWeights.SemiBold, FontStretches.Normal);

    public static readonly DependencyProperty PictureProperty = Property<BitmapSource?>(nameof(Picture), null);
    public static readonly DependencyProperty FillProperty = Property<Brush?>(nameof(Fill), null);

    /// <summary>Буква или эмодзи.</summary>
    public static readonly DependencyProperty SignProperty = Property(nameof(Sign), "");

    public BitmapSource? Picture
    {
        get => (BitmapSource?)GetValue(PictureProperty);
        set => SetValue(PictureProperty, value);
    }

    public Brush? Fill
    {
        get => (Brush?)GetValue(FillProperty);
        set => SetValue(FillProperty, value);
    }

    public string Sign
    {
        get => (string)GetValue(SignProperty);
        set => SetValue(SignProperty, value);
    }

    private static DependencyProperty Property<T>(string name, T initial) =>
        DependencyProperty.Register(name, typeof(T), typeof(Face), new FrameworkPropertyMetadata(initial, FrameworkPropertyMetadataOptions.AffectsRender));

    protected override void OnRender(DrawingContext drawing)
    {
        var side = Math.Min(ActualWidth, ActualHeight);
        if (side <= 0) return;
        var (middle, radius) = (new Point(ActualWidth / 2, ActualHeight / 2), side / 2);
        if (Picture is { } picture)
        {
            var brush = new ImageBrush(picture) { Stretch = Stretch.UniformToFill };
            RenderOptions.SetBitmapScalingMode(brush, BitmapScalingMode.HighQuality);
            drawing.DrawEllipse(brush, null, middle, radius, radius);
            return;
        }
        drawing.DrawEllipse(Fill, null, middle, radius, radius);
        if (Sign.Length == 0) return;
        var isLetter = Sign.Length == 1;
        var text = new FormattedText(Sign, CultureInfo.CurrentUICulture, FlowDirection.LeftToRight, Letters, side * (isLetter ? 0.42 : 0.5), Brushes.White, VisualTreeHelper.GetDpi(this).PixelsPerDip);
        // Буквы ставим по середине самого рисунка: у эмодзи вокруг него свои поля.
        var ink = text.BuildGeometry(default).Bounds;
        if (ink.IsEmpty) return;
        drawing.DrawText(text, new Point(middle.X - ink.X - ink.Width / 2, middle.Y - ink.Y - ink.Height / 2));
    }
}

/// <summary>Обрезает содержимое по скруглённым углам. У каждого угла свой радиус.</summary>
public sealed class Crop : Decorator
{
    public static readonly DependencyProperty CornerProperty = DependencyProperty.Register(nameof(Corner), typeof(CornerRadius), typeof(Crop),
        new FrameworkPropertyMetadata(new CornerRadius(12), (place, _) => ((Crop)place).Cut()));

    public CornerRadius Corner
    {
        get => (CornerRadius)GetValue(CornerProperty);
        set => SetValue(CornerProperty, value);
    }

    protected override void OnRenderSizeChanged(SizeChangedInfo change)
    {
        base.OnRenderSizeChanged(change);
        Cut();
    }

    private void Cut()
    {
        var (width, height) = (ActualWidth, ActualHeight);
        if (width <= 0 || height <= 0) return;
        var most = Math.Min(width, height) / 2;
        var (topLeft, topRight, bottomRight, bottomLeft) = (Math.Min(Corner.TopLeft, most), Math.Min(Corner.TopRight, most), Math.Min(Corner.BottomRight, most), Math.Min(Corner.BottomLeft, most));
        var shape = new StreamGeometry();
        using (var line = shape.Open())
        {
            line.BeginFigure(new Point(topLeft, 0), true, true);
            line.LineTo(new Point(width - topRight, 0), false, false);
            Turn(new Point(width, topRight), topRight);
            line.LineTo(new Point(width, height - bottomRight), false, false);
            Turn(new Point(width - bottomRight, height), bottomRight);
            line.LineTo(new Point(bottomLeft, height), false, false);
            Turn(new Point(0, height - bottomLeft), bottomLeft);
            line.LineTo(new Point(0, topLeft), false, false);
            Turn(new Point(topLeft, 0), topLeft);

            void Turn(Point to, double radius) => line.ArcTo(to, new Size(radius, radius), 0, false, SweepDirection.Clockwise, false, false);
        }
        shape.Freeze();
        Clip = shape;
    }
}
