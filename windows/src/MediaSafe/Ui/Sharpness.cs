using System.Windows;
using System.Windows.Media;

namespace MediaSafe.Ui;

/// <summary>Сколько точек экрана приходится на одну точку элемента: масштаб Windows, умноженный на масштаб самой программы.</summary>
public static class Sharpness
{
    public static double Of(Visual place)
    {
        var scale = VisualTreeHelper.GetDpi(place).DpiScaleX;
        if (PresentationSource.FromVisual(place)?.RootVisual is not { } root || root == place || !root.IsAncestorOf(place)) return scale;
        var way = place.TransformToAncestor(root);
        return scale * Math.Clamp((way.Transform(new Point(1, 0)) - way.Transform(default)).Length, 0.5, 4);
    }
}
