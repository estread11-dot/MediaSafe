using System.Windows.Threading;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MediaSafe.Media;
using MediaSafe.Storage;
using MediaSafe.Vault;

namespace MediaSafe.Ui;

/// <summary>Видео, которое играет прямо в ленте: маленькое, по кругу и сначала без звука.</summary>
public sealed partial class MiniPlayer : ObservableObject, IDisposable
{
    private readonly DispatcherTimer timer;
    private readonly FeedVideos owner;

    [ObservableProperty] private string left = "";
    [ObservableProperty] private bool isMuted = true;

    /// <summary>Первый кадр уже есть. До этого видна миниатюра.</summary>
    [ObservableProperty] private bool isRunning;

    internal MiniPlayer(FeedVideos owner, ItemModel item, Stream stream, TimeSpan start, double volume)
    {
        (this.owner, Item) = (owner, item);
        Player = new Playback(stream, item.Card.Mime) { IsMuted = true, IsLooping = true, Volume = volume };
        if (start > TimeSpan.Zero) Player.StartAt(start);
        Player.Play();
        timer = new DispatcherTimer(TimeSpan.FromMilliseconds(200), DispatcherPriority.Background, (_, _) => Look(), Dispatcher.CurrentDispatcher);
    }

    public ItemModel Item { get; }
    public Playback Player { get; }

    private void Look()
    {
        if (Player.HasFailed)
        {
            // Windows такое видео не играет. Миниатюра с кнопкой остаётся, а причину объяснит просмотр.
            owner.Refuse(this);
            return;
        }
        IsRunning |= Player.State == PlaybackState.Playing && Player.Position > TimeSpan.Zero;
        Left = Player.IsOpened ? Words.Length((Player.Length - Player.Position).TotalSeconds) : Item.Length;
    }

    /// <summary>Звук включается только у одного видео.</summary>
    [RelayCommand]
    private void ToggleSound() => owner.GiveSound(this, IsMuted);

    internal void Mute(bool mute) => IsMuted = Player.IsMuted = mute;

    public void Dispose()
    {
        timer.Stop();
        Task.Run(Player.Dispose).Watch("Закрытие видео в ленте");
    }
}

/// <summary>
/// Решает, какие видео сейчас играют в ленте: те, что видны целиком и не слишком тяжёлые. Прокрутили мимо —
/// видео закрывается, и расшифрованного от него в памяти не остаётся.
/// </summary>
public sealed class FeedVideos(Engine engine)
{
    /// <summary>Тяжёлые видео ради картинки в ленте не скачиваются.</summary>
    public const long Largest = 50L << 20;

    /// <summary>Больше одновременно играть не должно: каждое занимает видеокарту и сеть.</summary>
    private const int AtOnce = 3;

    private readonly List<MiniPlayer> playing = [];
    private readonly HashSet<string> refused = [];
    private readonly Dictionary<string, TimeSpan> places = [];
    private bool isPaused, isWaiting;

    public IReadOnlyList<MiniPlayer> Playing => playing;

    /// <summary>Какие видео видны на экране, самые заметные первыми.</summary>
    public void Show(IReadOnlyList<ItemModel> visible)
    {
        if (isPaused) visible = [];
        // Пока шифруются новые файлы, лента бежит, и каждое добавленное видео начинало бы играть. При загрузке сотен
        // видео это лишняя работа для видеокарты: новые ждут конца, а то, что уже играет, не прерывается.
        isWaiting = visible.Count > 0 && engine.Importer.IsBusy;
        var wanted = visible.Where(item => Fits(item) && (item.Mini is not null || !isWaiting)).Take(AtOnce).ToList();
        foreach (var old in playing.Where(player => !wanted.Contains(player.Item)).ToList()) Close(old);
        foreach (var item in wanted.Where(item => item.Mini is null))
        {
            var player = new MiniPlayer(this, item, engine.Play(item.ChatId, item.Card), places.GetValueOrDefault(item.Id), engine.Options.Current.Volume);
            playing.Add(player);
            item.Mini = player;
        }
    }

    /// <summary>Всё зашифровано, и видео, которые этого ждали, могут играть. Правдой отвечает один раз.</summary>
    public bool CanResume()
    {
        if (!isWaiting || engine.Importer.IsBusy) return false;
        isWaiting = false;
        return true;
    }

    /// <summary>Открыт просмотр или окно свернули: в ленте всё останавливается.</summary>
    public void Pause(bool pause)
    {
        isPaused = pause;
        if (pause) Show([]);
    }

    /// <summary>Где остановилось видео в ленте: просмотр продолжит с этого места.</summary>
    public TimeSpan PlaceOf(ItemModel item) => item.Mini?.Player.Position ?? TimeSpan.Zero;

    /// <summary>Просмотр закрыли. В ленте видео пойдёт дальше оттуда же.</summary>
    public void Remember(ItemModel item, TimeSpan place) => places[item.Id] = place;

    private bool Fits(ItemModel item) => engine.Options.Current.FeedVideo == FeedVideo.Small && item.Card.Type == ItemType.Video && !item.IsVeiled && item.State != ItemState.Missing && !refused.Contains(item.Id)
        && (item.Card.Size <= Largest || item.Mini is not null || item.Trust == Trust.Open || engine.Originals.IsHere(item.Card));

    internal void Refuse(MiniPlayer player)
    {
        refused.Add(player.Item.Id);
        Close(player);
    }

    internal void GiveSound(MiniPlayer player, bool sound)
    {
        foreach (var other in playing) other.Mute(other != player || !sound);
    }

    private void Close(MiniPlayer player)
    {
        playing.Remove(player);
        if (player.Player.IsOpened) places[player.Item.Id] = player.Player.Position;
        player.Item.Mini = null;
        player.Dispose();
    }
}
