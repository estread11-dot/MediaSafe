using System.Windows.Threading;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MediaSafe.Crypto;
using MediaSafe.Media;
using MediaSafe.Storage;

namespace MediaSafe.Ui;

/// <summary>Видео или звук в просмотрщике: пауза, перемотка, громкость.</summary>
public sealed partial class PlayerModel : ObservableObject, IDisposable
{
    /// <summary>Пока ползунок тащат, не перематываем на каждое движение: каждая перемотка требует новых данных.</summary>
    private static readonly TimeSpan SeekPause = TimeSpan.FromMilliseconds(160);

    private readonly SealedReader reader;
    private readonly OptionsStore options;
    private readonly DispatcherTimer timer;
    private double? wanted;
    private DateTime seekAt;

    [ObservableProperty] private double length;
    [ObservableProperty] private string time = "";
    [ObservableProperty] private bool isPlaying;
    [ObservableProperty] private bool isWaiting = true;
    [ObservableProperty] private string error = "";
    [ObservableProperty] private bool isMuted;

    public PlayerModel(SealedReader reader, string mime, bool isVideo, OptionsStore options)
    {
        (this.reader, this.options, IsVideo) = (reader, options, isVideo);
        Player = new Playback(reader, mime) { Volume = options.Current.Volume };
        timer = new DispatcherTimer(TimeSpan.FromMilliseconds(100), DispatcherPriority.Normal, (_, _) => Refresh(), Dispatcher.CurrentDispatcher);
        Player.Play();
    }

    public Playback Player { get; }
    public bool IsVideo { get; }

    /// <summary>Место в записи, в секундах.</summary>
    public double Place
    {
        get => wanted ?? Player.Position.TotalSeconds;
        set
        {
            wanted = Math.Clamp(value, 0, Math.Max(0, Length));
            seekAt = DateTime.UtcNow + SeekPause;
            Describe();
        }
    }

    public double Volume
    {
        get => Player.Volume;
        set
        {
            Player.Volume = value;
            if (value > 0) IsMuted = Player.IsMuted = false;
            OnPropertyChanged();
        }
    }

    /// <summary>Запись и правда идёт, а не ждёт данных из сети.</summary>
    public bool IsMoving => Player.State == PlaybackState.Playing;

    /// <summary>Экран не должен погаснуть посреди видео.</summary>
    public bool KeepsAwake => IsVideo && IsPlaying;

    [RelayCommand]
    public void Toggle()
    {
        if (Player.State is PlaybackState.Playing or PlaybackState.Waiting) Player.Pause();
        else Player.Play();
        Refresh();
    }

    [RelayCommand]
    private void Mute() => IsMuted = Player.IsMuted = !Player.IsMuted;

    public void Jump(double seconds) => Place = Place + seconds;

    private void Refresh()
    {
        if (wanted is { } place && DateTime.UtcNow >= seekAt)
        {
            Player.Position = TimeSpan.FromSeconds(place);
            wanted = null;
        }
        var state = Player.State;
        Length = Player.IsOpened ? Player.Length.TotalSeconds : 0;
        IsPlaying = state is PlaybackState.Playing or PlaybackState.Waiting;
        IsWaiting = state is PlaybackState.Opening or PlaybackState.Waiting;
        if (state == PlaybackState.Failed && Error.Length == 0) Error = Explain();
        Describe();
    }

    /// <summary>Виноват сам файл, связь или то, что Windows не знает такого вида записи.</summary>
    private string Explain() => reader.Failure switch
    {
        SealBrokenException or Telegram.TdError => Messages.Of(reader.Failure),
        _ => IsVideo
            ? "Windows не умеет проигрывать такое видео. Лучше всего подходит MP4 с видео H.264. Можно сохранить обычную копию и открыть её в другой программе."
            : "Windows не умеет проигрывать такой звук. Лучше всего подходят MP3 и M4A. Можно сохранить обычную копию и открыть её в другой программе.",
    };

    private void Describe()
    {
        Time = Length > 0 ? $"{Words.Length(Place)} / {Words.Length(Length)}" : "";
        OnPropertyChanged(nameof(Place));
    }

    public void Dispose()
    {
        timer.Stop();
        var volume = Player.Volume;
        if (Math.Abs(options.Current.Volume - volume) > 0.001) options.Update(known => known with { Volume = volume });
        // Плеер может ждать данных из сети, поэтому прощаемся с ним не в потоке окна.
        Task.Run(Player.Dispose).Watch("Закрытие плеера");
    }
}
