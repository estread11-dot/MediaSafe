using System.Collections.Concurrent;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Vault;

namespace MediaSafe.Work;

public enum UploadPhase
{
    Starting,

    /// <summary>Нужен вход в Telegram.</summary>
    SignedOut,

    Offline,

    /// <summary>Telegram попросил подождать.</summary>
    Busy,

    Working,

    /// <summary>Всё отправлено.</summary>
    Idle,

    /// <summary>Не получается записать на диск.</summary>
    Broken,
}

/// <summary>Что показать об отправке прямо сейчас.</summary>
public sealed record UploadView
{
    public UploadPhase Phase { get; init; }

    /// <summary>Отправка, которая сейчас в работе.</summary>
    public string Current { get; init; } = "";

    /// <summary>Сколько байт из неё уже на сервере.</summary>
    public long Done { get; init; }

    public DateTimeOffset BusyUntil { get; init; }
    public string Error { get; init; } = "";
}

/// <summary>
/// Отправляет очередь в Telegram. Работает и при запертом архиве: ключи ему не нужны.
///
/// Каждый файл сначала помечается на диске, потом отправляется, а из очереди уходит, только когда Telegram
/// подтвердил все части. После обрыва программа ищет файл в группе по случайному имени и лишь потом повторяет.
/// </summary>
public sealed class Uploader(Outbox outbox, Account account, IDepot depot, Cache cache, TimeProvider time)
{
    /// <summary>Правка названия или комментария не должна ждать, пока уйдёт большое видео.</summary>
    private const long Small = 1 << 20;

    /// <summary>Очереди надо записывать, что уже ушло. Если диск полон, место уступает кеш.</summary>
    private const long DiskSlack = 32 << 20;

    private static readonly TimeSpan BlockedTime = TimeSpan.FromMinutes(10);
    private static readonly TimeSpan NetworkPause = TimeSpan.FromSeconds(15);

    private readonly Bell bell = new(time);
    private readonly Lock gate = new();
    private readonly ConcurrentDictionary<string, (DateTimeOffset Until, Refusal Refusal)> blocked = new();
    private UploadView view = new();
    private int troubles;
    private DateTimeOffset busyUntil;

    /// <summary>Что отправляется прямо сейчас и как это прервать.</summary>
    private (string Shipment, CancellationTokenSource Drop)? flight;

    /// <summary>Файл появился в группе.</summary>
    public event Action<long, StoredFile>? Posted;

    /// <summary>Материал ушёл целиком: у каждого файла есть номер сообщения.</summary>
    public event Action<Shipment>? Finished;

    public UploadView View
    {
        get
        {
            lock (gate) return view;
        }
    }

    /// <summary>Растёт, когда Telegram что-то не принял или это решили попробовать снова.</summary>
    public int TroubleVersion => Volatile.Read(ref troubles);

    /// <summary>Почему отправка стоит. Null, если с ней всё в порядке.</summary>
    public Refusal? TroubleOf(string shipment) => blocked.TryGetValue(shipment, out var trouble) ? trouble.Refusal : null;

    public void Wake() => bell.Ring();

    /// <summary>Материал удалили, пока он уходил. Досылать гигабайты, чтобы тут же их стереть, незачем.</summary>
    public void Drop(string shipment)
    {
        lock (gate)
            if (flight is { } now && now.Shipment == shipment) now.Drop.Cancel();
    }

    /// <summary>Попробовать снова то, что Telegram не принял.</summary>
    public void Retry()
    {
        blocked.Clear();
        Interlocked.Increment(ref troubles);
        Wake();
    }

    public async Task Run(CancellationToken stop)
    {
        while (!stop.IsCancellationRequested)
        {
            var pause = TimeSpan.FromSeconds(1);
            try
            {
                if (await Step(stop).ConfigureAwait(false)) continue;
            }
            catch (TdError e)
            {
                if (!Refusal.IsConnection(e)) ErrorLog.Write("Отправка", e);
                pause = NetworkPause;
            }
            catch (Exception e) when (!stop.IsCancellationRequested)
            {
                // Чаще всего это диск. Очередь не должна из-за него встать навсегда.
                ErrorLog.Write("Отправка", e);
                if (e is IOException) cache.Shrink(DiskSlack);
                Show(new UploadView { Phase = UploadPhase.Broken, Error = e.Message });
                pause = NetworkPause;
            }
            await bell.Wait(pause, stop).ConfigureAwait(false);
        }
    }

    /// <summary>Делает одно дело. Ложь — делать пока нечего.</summary>
    internal async Task<bool> Step(CancellationToken stop)
    {
        var now = time.GetUtcNow();
        if (account.State.Value is not SignIn.Ready) return Show(new UploadView { Phase = account.State.Value is SignIn.Loading ? UploadPhase.Starting : UploadPhase.SignedOut });
        var ready = outbox.Items.Where(item => !blocked.TryGetValue(item.Id, out var trouble) || trouble.Until <= now).ToList();
        if (ready.Count == 0) return Show(new UploadView { Phase = UploadPhase.Idle });
        if (!account.Online.Value) return Show(new UploadView { Phase = UploadPhase.Offline });
        if (busyUntil > now) return Show(new UploadView { Phase = UploadPhase.Busy, BusyUntil = busyUntil });
        await Deliver(ready.FirstOrDefault(item => item.Size <= Small) ?? ready[0], stop).ConfigureAwait(false);
        return true;
    }

    private async Task Deliver(Shipment shipment, CancellationToken stop)
    {
        for (var i = 0; i < shipment.Files.Length; i++)
        {
            var file = shipment.Files[i];
            if (file.MessageId != 0) continue;
            var sent = shipment.Sent;
            Show(new UploadView { Phase = UploadPhase.Working, Current = shipment.Id, Done = sent });
            long message;
            if (file.Tried && await depot.Find(shipment.ChatId, DocName.Parse(file.Name)!.Value, shipment.Created).ConfigureAwait(false) is { } found)
            {
                message = found.Size == file.Size ? found.MessageId : 0;
            }
            else
            {
                if (!file.Tried && !outbox.Update(shipment = shipment with { Files = shipment.Files.SetItem(i, file = file with { Tried = true }) })) return;
                switch (await Send(shipment, file, sent, stop).ConfigureAwait(false))
                {
                    case SendResult.Dropped:
                        return;
                    case SendResult.Sent answer:
                        message = answer.StoredSize == file.Size ? answer.MessageId : 0;
                        break;
                    case SendResult.Refused refused:
                        Handle(refused.Refusal, shipment);
                        return;
                    default:
                        // Что стало с файлом, покажет группа, когда связь восстановится.
                        await bell.Wait(TimeSpan.FromSeconds(1), stop).ConfigureAwait(false);
                        return;
                }
            }
            if (message == 0)
            {
                Handle(new Refusal(RefusalReason.Rejected, "Telegram сохранил файл не целиком"), shipment);
                return;
            }
            if (outbox.Update(shipment = shipment with { Files = shipment.Files.SetItem(i, file with { MessageId = message }) })) continue;
            // Пока файл уходил, пользователь удалил материал. В группе от него ничего не должно остаться.
            await depot.Delete(shipment.ChatId, [message]).ConfigureAwait(false);
            return;
        }
        Finish(shipment);
    }

    private async Task<SendResult> Send(Shipment shipment, ShipmentFile file, long sent, CancellationToken stop)
    {
        using var drop = new CancellationTokenSource();
        lock (gate) flight = (shipment.Id, drop);
        try
        {
            // Удалить могли и за миг до этого.
            if (!IsQueued(shipment)) return new SendResult.Dropped();
            return await depot.Send(shipment.ChatId, outbox.PathOf(shipment, file), done => Show(new UploadView { Phase = UploadPhase.Working, Current = shipment.Id, Done = sent + done }), drop.Token, stop).ConfigureAwait(false);
        }
        finally
        {
            lock (gate) flight = null;
        }
    }

    private void Finish(Shipment shipment)
    {
        foreach (var file in shipment.Files) Posted?.Invoke(shipment.ChatId, new StoredFile(DocName.Parse(file.Name)!.Value, file.MessageId, file.Size, time.GetUtcNow()));
        // Отправленное сразу остаётся в кеше: это тот же самый шифротекст, скачивать его незачем.
        foreach (var file in shipment.Files)
            if (outbox.PathOf(shipment, file) is var path && File.Exists(path)) cache.Adopt(DocName.Parse(file.Name)!.Value, path);
        // Сначала сообщаем, потом убираем из очереди: исходный файл в папке ни на миг не должен показаться новым.
        Finished?.Invoke(shipment);
        outbox.Remove(shipment.Id);
        blocked.TryRemove(shipment.Id, out _);
    }

    private bool IsQueued(Shipment shipment) => outbox.Items.Any(item => item.Id == shipment.Id && item.ChatId == shipment.ChatId);

    private void Handle(Refusal refusal, Shipment shipment)
    {
        // Отказала прежняя группа, а отправка уже ждёт в новой. К новой этот отказ не относится.
        if (!IsQueued(shipment)) return;
        var now = time.GetUtcNow();
        switch (refusal.Reason)
        {
            case RefusalReason.Network:
                busyUntil = now + NetworkPause;
                break;
            case RefusalReason.Busy:
                busyUntil = now + (refusal.RetryAfter > TimeSpan.Zero ? refusal.RetryAfter : TimeSpan.FromMinutes(1));
                break;
            case RefusalReason.SignedOut:
                break;
            default:
                blocked[shipment.Id] = (now + BlockedTime, refusal);
                Interlocked.Increment(ref troubles);
                break;
        }
    }

    private bool Show(UploadView next)
    {
        lock (gate) view = next;
        return false;
    }
}
