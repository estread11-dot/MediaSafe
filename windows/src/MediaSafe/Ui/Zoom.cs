using System.Windows.Media;
using CommunityToolkit.Mvvm.ComponentModel;

namespace MediaSafe.Ui;

/// <summary>
/// Масштаб программы. Меню и подсказки живут отдельно от окна и вместе с ним не увеличиваются, поэтому берут его отсюда:
/// привязка доходит до них и тогда, когда они закрыты.
/// </summary>
public sealed partial class Zoom : ObservableObject
{
    public static Zoom Now { get; } = new();

    [ObservableProperty] private Transform transform = Transform.Identity;
}
