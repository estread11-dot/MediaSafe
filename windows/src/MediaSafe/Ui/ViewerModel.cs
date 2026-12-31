using System.Windows.Media.Imaging;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MediaSafe.Crypto;
using MediaSafe.Media;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Vault;
using MediaSafe.Work;

namespace MediaSafe.Ui;

/// <summary>
/// Просмотр поверх окна. Всё расшифровывается только в памяти: снимок целиком, а видео и звук кусками, по
/// мере того как их просит плеер. Закрыли просмотр — и расшифрованного больше нет.
/// </summary>
public sealed partial class ViewerModel : ObservableObject
{
    /// <summary>Соседние снимки держим наготове, чтобы листать без ожидания.</summary>
    private const int Ready = 3;

    /// <summary>Сначала пусть пойдёт то, что открыли, а уж потом скачивается запас.</summary>
    private static readonly TimeSpan Pause = TimeSpan.FromMilliseconds(700);

    private readonly Engine engine;
    private readonly IViewerHost host;
    private readonly List<ItemModel> list;
    private readonly List<(string Id, BitmapSource Photo)> ready = [];
    private CancellationTokenSource turn = new();
    private bool isClosed, isDamaged;

    /// <summary>Куда листают: вперёд или назад. С той стороны и готовится следующее.</summary>
    private int way = 1;

    [ObservableProperty, NotifyPropertyChangedFor(nameof(Title), nameof(When), nameof(Place))] private ItemModel item = null!;
    [ObservableProperty, NotifyPropertyChangedFor(nameof(Shown))] private BitmapSource? photo;
    [ObservableProperty] private PlayerModel? player;
    [ObservableProperty] private bool isLoading;
    [ObservableProperty] private string error = "";
    [ObservableProperty] private bool isFull;

    /// <param name="engine">Программа без окна.</param>
    /// <param name="host">Главное окно.</param>
    /// <param name="list">Что листать.</param>
    /// <param name="start">С чего начать.</param>
    /// <param name="place">С какого места продолжить видео: в ленте оно уже шло.</param>
    public ViewerModel(Engine engine, IViewerHost host, IReadOnlyList<ItemModel> list, ItemModel start, TimeSpan place = default)
    {
        (this.engine, this.host, this.list) = (engine, host, [.. list]);
        Go(start, place);
    }

    public string Title => Item.Name;
    public string When => Words.When(Item.Card.Created, engine.Account.ServerNow);
    public string Place => list.Count > 1 ? $"{list.IndexOf(Item) + 1} из {list.Count}" : "";
    public bool HasPrevious => list.IndexOf(Item) > 0;
    public bool HasNext => list.IndexOf(Item) is >= 0 and var at && at < list.Count - 1;

    /// <summary>Пока снимок скачивается, на его месте видна миниатюра. Вместо повреждённого она только сбивала бы с толку.</summary>
    public BitmapSource? Shown => Photo ?? (isDamaged ? null : Item.Picture);

    [RelayCommand]
    private void Previous()
    {
        if (!HasPrevious) return;
        way = -1;
        Go(list[list.IndexOf(Item) - 1]);
    }

    [RelayCommand]
    private void Next()
    {
        if (!HasNext) return;
        way = 1;
        Go(list[list.IndexOf(Item) + 1]);
    }

    [RelayCommand]
    public void Close() => host.CloseViewer();

    [RelayCommand]
    private void ToggleFull() => IsFull = !IsFull;

    [RelayCommand]
    private void Save() => host.Save([Item]);

    [RelayCommand]
    private void Edit() => host.Edit(Item);

    [RelayCommand]
    private void Delete() => host.Delete([Item]);

    /// <summary>Материал удалили или исправили, пока его смотрят.</summary>
    public void Refresh(Func<ItemModel, bool> exists)
    {
        OnPropertyChanged(nameof(Title));
        OnPropertyChanged(nameof(When));
        if (exists(Item)) return;
        var at = list.IndexOf(Item);
        list.RemoveAll(known => !exists(known));
        if (list.Count == 0) Close();
        else Go(list[Math.Clamp(at, 0, list.Count - 1)]);
    }

    /// <summary>Забывает всё расшифрованное.</summary>
    public void Dispose()
    {
        isClosed = true;
        turn.Cancel();
        LeavePlayer();
        Photo = null;
        ready.Clear();
    }

    private void LeavePlayer()
    {
        if (Player is not { } player) return;
        Player = null;
        player.Finished -= OnFinished;
        host.LeaveVideo(Item, player.Player.IsOpened && player.Player.State != PlaybackState.Ended ? player.Player.Position : TimeSpan.Zero);
        player.Dispose();
    }

    /// <summary>Видео доиграло. Если так выбрано, само включается следующее, а после последнего первое.</summary>
    private void OnFinished()
    {
        if (Player?.Repeat != Repeat.All) return;
        way = 1;
        if (VideoAfter(Item) is { } next) Go(next);
    }

    private void Go(ItemModel next, TimeSpan place = default)
    {
        turn.Cancel();
        turn = new CancellationTokenSource();
        LeavePlayer();
        (Photo, Error, IsLoading, isDamaged) = (null, "", false, false);
        Item = next;
        OnPropertyChanged(nameof(HasPrevious));
        OnPropertyChanged(nameof(HasNext));
        OnPropertyChanged(nameof(Shown));
        if (next.Card.Type == ItemType.Photo) ShowPhoto(next, turn.Token).Watch("Просмотр снимка");
        else Play(next, place);
    }

    private void Play(ItemModel next, TimeSpan place)
    {
        if (next.State == ItemState.Missing) Error = "Этого файла пока нет в Telegram. Возможно, другое устройство ещё не закончило отправку.";
        else
        {
            Player = new PlayerModel(engine.Play(next.ChatId, next.Card), next.Card.Mime, isVideo: true, engine.Options, place);
            Player.Finished += OnFinished;
            LookAhead(next, turn.Token).Watch("Следующее видео");
        }
    }

    /// <summary>
    /// Готовит то, что откроют следом: снимок целиком, а у видео сначала начало, чтобы оно пошло сразу. Потом досматриваемое
    /// докачивается до конца, а за ним и следующее. Всё это тише того, что нужно плееру прямо сейчас.
    /// </summary>
    private async Task LookAhead(ItemModel now, CancellationToken stop)
    {
        try
        {
            var at = list.IndexOf(now);
            var beside = list.ElementAtOrDefault(at + way) ?? list.ElementAtOrDefault(at - way);
            // Включён показ подряд: следующим станет видео, даже если между ними снимки.
            if (now.Card.Type == ItemType.Video && Player?.Repeat == Repeat.All && VideoAfter(now) is { } following) beside = following;
            if (beside is { Card.Type: ItemType.Photo }) await Prepare(beside, stop);
            if (!engine.Options.Current.NextAhead || Metered.IsNow) return;
            await Task.Delay(Pause, stop);
            var next = beside is { Card.Type: ItemType.Video, Trust: not Trust.Open, State: not ItemState.Missing } && beside != now ? beside : null;
            // Очень большое видео вытеснило бы из кеша всё остальное. У такого готовится только начало.
            bool Fits(ItemModel item) => item.Card.Size < engine.Options.Current.CacheLimit / 3;
            if (next is not null) await engine.Originals.Warm(next.ChatId, next.Card, Originals.Start + 1, Calm, stop);
            if (now is { Card.Type: ItemType.Video, Trust: not Trust.Open } && Fits(now)) await engine.Originals.Warm(now.ChatId, now.Card, int.MaxValue, Calm, stop);
            if (next is not null && Fits(next)) await engine.Originals.Warm(next.ChatId, next.Card, int.MaxValue, Calm, stop);
        }
        catch (Exception e) when (e is TdError or IOException or OperationCanceledException or ObjectDisposedException or InvalidOperationException)
        {
            // Не вышло заранее, скачается, когда откроют.
        }

        async Task Calm(CancellationToken stop)
        {
            // С ноутбуком могли выйти из дома, и теперь сеть идёт от телефона.
            if (!engine.Options.Current.NextAhead || Metered.IsNow) throw new OperationCanceledException();
            while (Player is { IsWaiting: true }) await Task.Delay(Pause, stop).ConfigureAwait(false);
        }
    }

    private ItemModel? VideoAfter(ItemModel now)
    {
        var videos = list.Where(known => known.Card.Type == ItemType.Video && known.State != ItemState.Missing).ToList();
        return videos.Count == 0 ? null : videos[(videos.IndexOf(now) + 1) % videos.Count];
    }

    private async Task ShowPhoto(ItemModel next, CancellationToken stop)
    {
        IsLoading = true;
        try
        {
            var opened = await Open(next, stop);
            if (stop.IsCancellationRequested) return;
            Photo = opened;
        }
        catch (Exception e) when (e is TdError or SealBrokenException or PhotoUnreadableException or IOException)
        {
            if (stop.IsCancellationRequested) return;
            isDamaged = e is SealBrokenException;
            OnPropertyChanged(nameof(Shown));
            Error = next.State == ItemState.Missing ? "Этого снимка пока нет в Telegram. Возможно, другое устройство ещё не закончило отправку." : Messages.Of(e);
            return;
        }
        catch (Exception e) when (e is ObjectDisposedException or OperationCanceledException or InvalidOperationException)
        {
            return;
        }
        catch (Exception e)
        {
            // Молча показывать миниатюру вместо снимка нельзя: человек примет её за сам снимок.
            ErrorLog.Write("Просмотр снимка", e);
            if (!stop.IsCancellationRequested) Error = "Не получилось открыть этот снимок. Сохраните обычную копию и откройте её в другой программе.";
            return;
        }
        finally
        {
            if (!stop.IsCancellationRequested) IsLoading = false;
        }
        LookAhead(next, stop).Watch("Следующий снимок");
    }

    private async Task Prepare(ItemModel neighbour, CancellationToken stop)
    {
        try
        {
            await Open(neighbour, stop);
        }
        catch (Exception e) when (e is TdError or SealBrokenException or PhotoUnreadableException or IOException or ObjectDisposedException or OperationCanceledException or InvalidOperationException)
        {
            // Дойдёт очередь — покажем причину.
        }
    }

    private async Task<BitmapSource> Open(ItemModel next, CancellationToken stop)
    {
        if (ready.FirstOrDefault(known => known.Id == next.Id).Photo is { } known) return known;
        var opened = await Task.Run(() =>
        {
            using var reader = engine.Originals.Open(next.ChatId, next.Card);
            using var _ = stop.Register(reader.Dispose);
            try
            {
                return Photos.Open(reader);
            }
            catch (Exception) when (reader.Failure is SealBrokenException or TdError)
            {
                // Дело не в картинке, а в том, что её не удалось прочитать. Средства Windows причину теряют и
                // возвращают вместо неё безымянную ошибку.
                throw reader.Failure;
            }
        }, stop);
        if (isClosed) return opened;
        ready.Add((next.Id, opened));
        if (ready.Count > Ready) ready.RemoveAt(0);
        return opened;
    }
}

/// <summary>Что просмотрщик просит у главного окна.</summary>
public interface IViewerHost
{
    void CloseViewer();

    /// <summary>Видео перестали смотреть на этом месте.</summary>
    void LeaveVideo(ItemModel item, TimeSpan place);
    void Save(IReadOnlyList<ItemModel> items);
    void Edit(ItemModel item);
    void Delete(IReadOnlyList<ItemModel> items);
}
