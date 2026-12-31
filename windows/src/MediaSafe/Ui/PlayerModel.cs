using System.Windows.Threading;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MediaSafe.Crypto;
using MediaSafe.Media;
using MediaSafe.Storage;

namespace MediaSafe.Ui;

/// <summary>Видео или звук: пауза, перемотка, громкость, скорость и повтор.</summary>
public sealed partial class PlayerModel : ObservableObject, IDisposable
{
    private static readonly double[] Speeds = [1, 1.25, 1.5, 2, 0.5];

    /// <summary>Пока ползунок тащат, не перематываем на каждое движение: каждая перемотка требует новых данных.</summary>
    private static readonly TimeSpan SeekPause = TimeSpan.FromMilliseconds(160);

    private readonly Stream stream;
    private readonly OptionsStore options;
    private readonly DispatcherTimer timer;
    private double? wanted;
    private DateTime seekAt;
    private bool hasFinished;

    [ObservableProperty] private double length;
    [ObservableProperty] private string time = "";
    [ObservableProperty] private bool isPlaying;
    [ObservableProperty] private bool isWaiting = true;
    [ObservableProperty] private string error = "";
    [ObservableProperty] private bool isMuted;

    /// <param name="stream">Запись: расшифровка по ходу дела или открытый файл. Закроет её плеер.</param>
    /// <param name="mime">Её вид.</param>
    /// <param name="isVideo">Видео или звук.</param>
    /// <param name="options">Громкость и повтор.</param>
    /// <param name="start">С какого места начать.</param>
    public PlayerModel(Stream stream, string mime, bool isVideo, OptionsStore options, TimeSpan start = default)
    {
        (this.stream, this.options, IsVideo) = (stream, options, isVideo);
        Player = new Playback(stream, mime) { Volume = options.Current.Volume, IsLooping = Repeat == Repeat.One };
        if (start > TimeSpan.Zero) Player.StartAt(start);
        timer = new DispatcherTimer(TimeSpan.FromMilliseconds(100), DispatcherPriority.Normal, (_, _) => Refresh(), Dispatcher.CurrentDispatcher);
        Player.Play();
    }

    /// <summary>Запись доиграла до конца. Когда включён повтор по кругу, этого не бывает.</summary>
    public event Action? Finished;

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

    /// <summary>Что делать, когда запись кончится. У видео и у музыки это помнится отдельно.</summary>
    public Repeat Repeat
    {
        get => IsVideo ? options.Current.VideoRepeat : options.Current.MusicRepeat;
        set
        {
            options.Update(known => IsVideo ? known with { VideoRepeat = value } : known with { MusicRepeat = value });
            Player.IsLooping = value == Repeat.One;
            OnPropertyChanged();
            OnPropertyChanged(nameof(RepeatHint));
        }
    }

    public string RepeatHint => (IsVideo, Repeat) switch
    {
        (true, Repeat.One) => "По кругу играет это видео",
        (true, Repeat.All) => "Дальше само включится следующее видео",
        (true, _) => "Повтор выключен: видео остановится в конце",
        (false, Repeat.One) => "По кругу играет эта песня",
        (false, Repeat.All) => "По кругу играют все песни",
        _ => "Песни играют подряд до последней",
    };

    public double Speed => Player.Speed;
    public string SpeedText => $"{Player.Speed:0.##}×";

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

    /// <summary>Выключен, одна запись по кругу, все подряд.</summary>
    [RelayCommand]
    private void TurnRepeat() => Repeat = (Repeat)(((int)Repeat + 1) % 3);

    [RelayCommand]
    private void TurnSpeed()
    {
        Player.Speed = Speeds[(Array.IndexOf(Speeds, Player.Speed) + 1) % Speeds.Length];
        OnPropertyChanged(nameof(Speed));
        OnPropertyChanged(nameof(SpeedText));
    }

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
        if (state != PlaybackState.Ended) hasFinished = false;
        else if (!hasFinished)
        {
            hasFinished = true;
            Finished?.Invoke();
        }
    }

    /// <summary>Виноват сам файл, связь или то, что Windows не знает такого вида записи.</summary>
    private string Explain() => (stream as SealedReader)?.Failure switch
    {
        SealBrokenException or Telegram.TdError => Messages.Of(((SealedReader)stream).Failure!),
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
