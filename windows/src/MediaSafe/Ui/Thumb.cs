using System.ComponentModel;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;

namespace MediaSafe.Ui;

/// <summary>
/// Миниатюра с круглыми углами. Просит картинку, только пока сама видна на экране. Если картинку спрятали,
/// рисует на её месте заглушку: голубой туман, как у скрытых снимков в Telegram.
/// </summary>
public sealed class Thumb : FrameworkElement
{
    private static readonly Brush Mist = MakeMist();

    public static readonly DependencyProperty ItemProperty = DependencyProperty.Register(nameof(Item), typeof(ItemModel), typeof(Thumb),
        new PropertyMetadata(null, (place, change) => ((Thumb)place).OnItemChanged((ItemModel?)change.OldValue, (ItemModel?)change.NewValue)));

    public static readonly DependencyProperty BackProperty = DependencyProperty.Register(nameof(Back), typeof(Brush), typeof(Thumb),
        new FrameworkPropertyMetadata(Brushes.Transparent, FrameworkPropertyMetadataOptions.AffectsRender));

    private bool isWatching;
    private AnimationClock? fade;
    private BitmapSource? shown;

    public Thumb()
    {
        Loaded += (_, _) => Watch();
        Unloaded += (_, _) => Unwatch(Item);
    }

    public ItemModel? Item
    {
        get => (ItemModel?)GetValue(ItemProperty);
        set => SetValue(ItemProperty, value);
    }

    public Brush Back
    {
        get => (Brush)GetValue(BackProperty);
        set => SetValue(BackProperty, value);
    }

    public double Corner { get; set; } = 8;

    private void OnItemChanged(ItemModel? old, ItemModel? next)
    {
        Unwatch(old);
        (shown, fade) = (next?.Picture, null);
        if (IsLoaded) Watch();
        InvalidateVisual();
    }

    private void Watch()
    {
        if (isWatching || Item is not { } item) return;
        isWatching = true;
        item.PropertyChanged += OnItemProperty;
        item.Watch();
        Take(item, isNew: false);
    }

    private void Unwatch(ItemModel? item)
    {
        if (!isWatching || item is null) return;
        isWatching = false;
        item.PropertyChanged -= OnItemProperty;
        item.Unwatch();
    }

    private void OnItemProperty(object? sender, PropertyChangedEventArgs change)
    {
        if (change.PropertyName == nameof(ItemModel.Picture) && sender is ItemModel item) Take(item, isNew: true);
        if (change.PropertyName == nameof(ItemModel.IsVeiled)) InvalidateVisual();
    }

    private void Take(ItemModel item, bool isNew)
    {
        if (ReferenceEquals(shown, item.Picture)) return;
        shown = item.Picture;
        fade = isNew && shown is not null ? new DoubleAnimation(0, 1, TimeSpan.FromMilliseconds(160)).CreateClock() : null;
        InvalidateVisual();
    }

    protected override void OnRender(DrawingContext drawing)
    {
        var place = new Rect(RenderSize);
        drawing.DrawRoundedRectangle(Back, null, place, Corner, Corner);
        if (place.Width <= 0 || place.Height <= 0) return;
        if (Item is { IsVeiled: true })
        {
            drawing.DrawRoundedRectangle((Brush)FindResource("Veil"), null, place, Corner, Corner);
            drawing.DrawRoundedRectangle(Mist, null, place, Corner, Corner);
            return;
        }
        if (shown is null) return;
        var brush = new ImageBrush(shown) { Stretch = Stretch.UniformToFill };
        RenderOptions.SetBitmapScalingMode(brush, BitmapScalingMode.HighQuality);
        if (fade is not null) drawing.PushOpacity(1, fade);
        drawing.DrawRoundedRectangle(brush, null, place, Corner, Corner);
        if (fade is not null) drawing.Pop();
    }

    /// <summary>Светлые точки, разбросанные как попало. Узор повторяется, но этого не видно.</summary>
    private static Brush MakeMist()
    {
        const double side = 160;
        // Одно и то же начало: на всех заглушках точки стоят одинаково и при перерисовке не прыгают.
        var random = new Random(7);
        var dots = new DrawingGroup();
        using (var drawing = dots.Open())
        {
            drawing.DrawRectangle(Brushes.Transparent, null, new Rect(0, 0, side, side));
            for (var i = 0; i < 300; i++)
            {
                var white = new SolidColorBrush(Color.FromArgb((byte)random.Next(40, 200), 255, 255, 255));
                var size = 0.5 + random.NextDouble() * 0.7;
                drawing.DrawEllipse(white, null, new Point(random.NextDouble() * side, random.NextDouble() * side), size, size);
            }
        }
        var whole = new Rect(0, 0, side, side);
        var brush = new DrawingBrush(dots) { TileMode = TileMode.Tile, Stretch = Stretch.None, Viewport = whole, ViewportUnits = BrushMappingMode.Absolute, Viewbox = whole, ViewboxUnits = BrushMappingMode.Absolute };
        RenderOptions.SetCachingHint(brush, CachingHint.Cache);
        brush.Freeze();
        return brush;
    }
}
