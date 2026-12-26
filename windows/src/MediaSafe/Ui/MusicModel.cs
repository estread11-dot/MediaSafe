using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MediaSafe.Storage;

namespace MediaSafe.Ui;

/// <summary>Музыка: играет в полоске наверху, пока листают ленту. Песни идут подряд, сверху вниз.</summary>
public sealed partial class MusicModel : ObservableObject, IDisposable
{
    /// <summary>В первые секунды «назад» значит прошлую песню, а потом — начало этой.</summary>
    private const double Restart = 3;

    private readonly Engine engine;
    private readonly IReadOnlyList<ItemModel> list;
    private bool wasPlaying;

    [ObservableProperty, NotifyPropertyChangedFor(nameof(HasPrevious), nameof(HasNext))] private ItemModel item = null!;
    [ObservableProperty] private PlayerModel player = null!;

    public MusicModel(Engine engine, IReadOnlyList<ItemModel> list, ItemModel start)
    {
        (this.engine, this.list) = (engine, list);
        Go(start);
    }

    /// <summary>Музыку закрыли, или она доиграла.</summary>
    public event Action? Closed;

    private int At => list.ToList().IndexOf(Item);
    public bool HasPrevious => list.Count > 1;
    public bool HasNext => list.Count > 1;

    [RelayCommand]
    private void Previous()
    {
        if (Player.Place > Restart || list.Count == 1) Player.Place = 0;
        else Go(list[(At - 1 + list.Count) % list.Count]);
    }

    [RelayCommand]
    private void Next() => Go(list[(At + 1) % list.Count]);

    [RelayCommand]
    public void Toggle()
    {
        Player.Toggle();
        // Плеер сообщает о переменах, но о самой первой паузе мог и не успеть.
        Item.IsPlaying = Player.IsPlaying;
    }

    [RelayCommand]
    public void Close()
    {
        Dispose();
        Closed?.Invoke();
    }

    /// <summary>Включили видео: музыка замолкает, а потом продолжается.</summary>
    public void Hold(bool hold)
    {
        if (hold)
        {
            wasPlaying = Player.IsPlaying;
            if (wasPlaying) Toggle();
        }
        else if (wasPlaying && !Player.IsPlaying) Toggle();
    }

    private void Go(ItemModel next)
    {
        Leave();
        Item = next;
        Player = new PlayerModel(engine.Originals.Open(next.ChatId, next.Card), next.Card.Mime, isVideo: false, engine.Options);
        Player.Finished += OnFinished;
        Player.PropertyChanged += OnPlayerChanged;
        (next.IsCurrent, next.IsPlaying) = (true, true);
    }

    private void OnPlayerChanged(object? sender, System.ComponentModel.PropertyChangedEventArgs change)
    {
        if (change.PropertyName == nameof(PlayerModel.IsPlaying)) Item.IsPlaying = Player.IsPlaying;
    }

    private void OnFinished()
    {
        var isLast = At == list.Count - 1;
        if (!isLast || Player.Repeat == Repeat.All) Next();
        else Close();
    }

    private void Leave()
    {
        if (Player is null) return;
        Player.Finished -= OnFinished;
        Player.PropertyChanged -= OnPlayerChanged;
        Player.Dispose();
        (Item.IsCurrent, Item.IsPlaying) = (false, false);
    }

    public void Dispose() => Leave();
}
