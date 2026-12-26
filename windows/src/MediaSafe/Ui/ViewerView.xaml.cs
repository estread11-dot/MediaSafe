using System.Windows;
using System.Windows.Input;
using System.Windows.Media.Animation;
using System.Windows.Threading;

namespace MediaSafe.Ui;

public partial class ViewerView
{
    private static readonly TimeSpan Stillness = TimeSpan.FromSeconds(2.5);

    private readonly DispatcherTimer resting;
    private Point lastPlace;

    public ViewerView()
    {
        InitializeComponent();
        resting = new DispatcherTimer(Stillness, DispatcherPriority.Background, (_, _) => Rest(), Dispatcher);
        Loaded += (_, _) => Focus();
        Unloaded += (_, _) => resting.Stop();
    }

    private ViewerModel? Model => DataContext as ViewerModel;

    /// <summary>Клавиши приходят от окна: где бы ни стоял курсор, листать и останавливать можно сразу.</summary>
    public bool OnKey(Key key)
    {
        if (Model is not { } model) return false;
        var player = model.Player;
        switch (key)
        {
            case Key.Escape when model.IsFull:
            case Key.F11 or Key.F:
                model.ToggleFullCommand.Execute(null);
                break;
            case Key.Escape:
                model.Close();
                break;
            case Key.Space when player is not null:
                player.Toggle();
                break;
            case Key.Left when player is not null:
                player.Jump(-5);
                break;
            case Key.Right when player is not null:
                player.Jump(5);
                break;
            case Key.Up when player is not null:
                player.Volume = Math.Min(1, player.Volume + 0.05);
                break;
            case Key.Down when player is not null:
                player.Volume = Math.Max(0, player.Volume - 0.05);
                break;
            case Key.Left or Key.PageUp:
                model.PreviousCommand.Execute(null);
                break;
            case Key.Right or Key.PageDown or Key.Space:
                model.NextCommand.Execute(null);
                break;
            case Key.OemPlus or Key.Add:
                Picture.Zoom(1.5);
                break;
            case Key.OemMinus or Key.Subtract:
                Picture.Zoom(1 / 1.5);
                break;
            case Key.D0 or Key.NumPad0:
                Picture.Reset();
                break;
            case Key.Delete:
                model.DeleteCommand.Execute(null);
                break;
            default:
                return false;
        }
        Awake();
        return true;
    }

    private void OnStageClick(object sender, MouseButtonEventArgs e)
    {
        if (Model is not { } model) return;
        // Нажатие на само видео ставит его на паузу, а мимо него — возвращает в ленту, как в Telegram.
        if (model.Player is { } player && Video.Holds(e.GetPosition(Video)))
        {
            if (e.ClickCount == 2) model.ToggleFullCommand.Execute(null);
            player.Toggle();
        }
        else if (e.ClickCount == 1) model.Close();
    }

    private void OnStageMove(object sender, MouseEventArgs e)
    {
        // Windows сообщает о движении, даже когда под неподвижной мышью что-то перерисовалось.
        var place = e.GetPosition(this);
        if ((place - lastPlace).Length < 2) return;
        lastPlace = place;
        Awake();
    }

    private void Awake()
    {
        resting.Stop();
        resting.Start();
        if (Controls.Opacity >= 1 && Controls.IsHitTestVisible) return;
        Controls.IsHitTestVisible = true;
        Cursor = null;
        Controls.BeginAnimation(OpacityProperty, new DoubleAnimation(1, TimeSpan.FromMilliseconds(120)));
    }

    private void Rest()
    {
        resting.Stop();
        if (Model is not { IsFull: true } model || model.Player is { IsPlaying: false } || Controls.IsMouseOver && Mouse.DirectlyOver != Controls && Mouse.DirectlyOver != Stage) return;
        Controls.IsHitTestVisible = false;
        Cursor = Cursors.None;
        Controls.BeginAnimation(OpacityProperty, new DoubleAnimation(0, TimeSpan.FromMilliseconds(260)));
    }
}
