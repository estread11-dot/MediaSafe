using System.Collections.Concurrent;
using System.Collections.Immutable;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Vault;

namespace MediaSafe.Work;

/// <summary>Как поживает страховка группы.</summary>
/// <param name="Left">Сколько файлов ещё не скопировано.</param>
/// <param name="IsLost">Запасной группы больше нет или в неё нельзя отправлять.</param>
/// <param name="Trouble">Почему копирование стоит. Null, если всё идёт.</param>
public sealed record ReserveView(int Left, bool IsLost, Refusal? Trouble)
{
    public static ReserveView Calm { get; } = new(0, false, null);
}

/// <summary>
/// Страховка от случайного удаления. Каждый файл архива копируется в запасную закрытую группу, копию делает сам
/// Telegram, поэтому заново ничего не загружается. Если файл пропал из основной группы, а в запасной он есть,
/// значит, его удалили мимо программы, и он возвращается.
///
/// Удаление из самой программы сначала стирает запасную копию и только потом основную. По этому порядку и другие
/// устройства видят, что удалили нарочно.
/// </summary>
public sealed class Reserve
{
    private const int Portion = 100;

    /// <summary>Вести о двух группах приходят вразнобой. Прежде чем возвращать, даём им догнать друг друга.</summary>
    private static readonly TimeSpan Grace = TimeSpan.FromSeconds(10);

    private static readonly TimeSpan Pause = TimeSpan.FromSeconds(1);
    private static readonly TimeSpan LookEvery = TimeSpan.FromMinutes(1);
    private static readonly TimeSpan ScanEvery = TimeSpan.FromHours(24);

    private readonly Catalog catalog;
    private readonly Account account;
    private readonly Chats chats;
    private readonly IDepot depot;
    private readonly Synchronizer synchronizer;
    private readonly TimeProvider time;
    private readonly Bell bell;

    /// <summary>Копирование и удаление не должны пересекаться: иначе копия легла бы в группу уже после удаления.</summary>
    private readonly SemaphoreSlim turn = new(1, 1);

    /// <summary>Какую запасную группу и когда просмотрели.</summary>
    private readonly ConcurrentDictionary<long, (long Reserve, DateTimeOffset At)> scanned = new();
    private readonly ConcurrentDictionary<long, DateTimeOffset> noticed = new();

    /// <summary>Когда ещё раз просмотреть группу после возвращения: другое устройство могло возвращать то же самое.</summary>
    private readonly ConcurrentDictionary<long, DateTimeOffset> tidying = new();

    private readonly ConcurrentDictionary<long, ReserveView> views = new();
    /// <summary>
    /// С какого времени файла нет в запасной группе. Так начинается и удаление на другом устройстве: за запасной
    /// копией вот-вот исчезнет основная. Скопировать её в это мгновение снова значило бы потом вернуть удалённое,
    /// поэтому сразу копируется только то, что отправила сама эта программа.
    /// </summary>
    private readonly ConcurrentDictionary<string, DateTimeOffset> absent = new();

    private int version;

    /// <summary>Telegram попросил подождать.</summary>
    private DateTimeOffset busyUntil;

    public Reserve(Catalog catalog, Account account, Chats chats, IDepot depot, Synchronizer synchronizer, TimeProvider time)
    {
        (this.catalog, this.account, this.chats, this.depot, this.synchronizer, this.time) = (catalog, account, chats, depot, synchronizer, time);
        bell = new Bell(time);
        depot.Arrived += (chatId, file) =>
        {
            // Копию сделало другое устройство.
            if (OwnerOf(chatId) is { } owner) Learn(owner.ChatId, [file]);
            Wake();
        };
        depot.Vanished += (chatId, messages) =>
        {
            if (OwnerOf(chatId) is { } owner)
            {
                var gone = messages.ToHashSet();
                catalog.Change(owner.ChatId, archive => archive with { Copies = archive.Copies.RemoveRange(archive.Copies.Where(copy => gone.Contains(copy.Value)).Select(copy => copy.Key)) });
            }
            Wake();
        };
        catalog.Closed += () =>
        {
            scanned.Clear();
            noticed.Clear();
            tidying.Clear();
            absent.Clear();
            views.Clear();
        };
    }

    /// <summary>В группу вернулись файлы, которые удалили мимо программы. Второе значение — сколько это материалов.</summary>
    public event Action<long, int>? Restored;

    /// <summary>Растёт, когда меняется то, что видно в окне.</summary>
    public int Version => Volatile.Read(ref version);

    public ReserveView ViewOf(long chatId) => views.GetValueOrDefault(chatId, ReserveView.Calm);

    public void Wake() => bell.Ring();

    /// <summary>Файл отправила эта программа: он новый, и ждать с его копией нечего.</summary>
    public void Note(StoredFile file)
    {
        absent[file.Name.ToString()] = DateTimeOffset.MinValue;
        Wake();
    }

    public async Task Run(CancellationToken stop)
    {
        while (!stop.IsCancellationRequested)
        {
            var isSoon = false;
            if (catalog.IsOpen && account.State.Value is SignIn.Ready && account.Online.Value && time.GetUtcNow() >= busyUntil)
                foreach (var archive in catalog.All.Where(archive => archive is { IsComplete: true, ReserveId: not 0 }))
                    isSoon |= await Care(archive.ChatId, archive.ReserveId, stop).ConfigureAwait(false);
            await bell.Wait(isSoon ? Grace : LookEvery, stop).ConfigureAwait(false);
        }
    }

    /// <returns>Правда, если скоро надо посмотреть снова.</returns>
    private async Task<bool> Care(long chatId, long reserve, CancellationToken stop)
    {
        await turn.WaitAsync(stop).ConfigureAwait(false);
        try
        {
            var session = catalog.Session;
            if (!await Scan(chatId, reserve, session, stop).ConfigureAwait(false)) return false;
            var isSoon = await Return(chatId, reserve, session, stop).ConfigureAwait(false);
            return await Copy(chatId, reserve, session, stop).ConfigureAwait(false) || isSoon;
        }
        catch (OperationCanceledException)
        {
            return false;
        }
        catch (Exception e)
        {
            var refusal = e is TdError error ? Refusal.Of(error) : new Refusal(RefusalReason.Rejected, e.Message);
            if (refusal.Reason == RefusalReason.Busy) busyUntil = time.GetUtcNow() + (refusal.RetryAfter > TimeSpan.Zero ? refusal.RetryAfter : LookEvery);
            if (refusal.Reason != RefusalReason.Network)
            {
                ErrorLog.Write("Запасная группа", e);
                Show(chatId, ViewOf(chatId) with { Trouble = refusal });
            }
            return false;
        }
        finally
        {
            turn.Release();
        }
    }

    /// <summary>Узнаёт, что лежит в запасной группе. Один раз за запуск и раз в сутки.</summary>
    private async Task<bool> Scan(long chatId, long reserve, int session, CancellationToken stop)
    {
        var now = time.GetUtcNow();
        if (scanned.TryGetValue(chatId, out var last) && last.Reserve == reserve && now - last.At < ScanEvery && !ViewOf(chatId).IsLost) return true;
        if (await chats.Find(reserve).ConfigureAwait(false) is not { CanSend: true })
        {
            Show(chatId, new ReserveView(0, IsLost: true, null));
            return false;
        }
        var copies = ImmutableDictionary.CreateBuilder<string, long>();
        var extra = new List<long>();
        var newest = 0L;
        for (var from = 0L; ;)
        {
            stop.ThrowIfCancellationRequested();
            var page = await depot.Page(reserve, from).ConfigureAwait(false);
            newest = Math.Max(newest, page.Newest);
            foreach (var file in page.Files)
                // Два устройства могли скопировать одно и то же одновременно. Остаётся то, что пришло раньше.
                if (copies.TryGetValue(file.Name.ToString(), out var twin))
                {
                    extra.Add(Math.Max(twin, file.MessageId));
                    copies[file.Name.ToString()] = Math.Min(twin, file.MessageId);
                }
                else copies[file.Name.ToString()] = file.MessageId;
            if (page.Next == 0) break;
            from = page.Next;
        }
        if (!IsStill(chatId, reserve, session)) return false;
        if (extra.Count > 0) await depot.Delete(reserve, extra).ConfigureAwait(false);
        catalog.Change(chatId, archive => archive.ReserveId != reserve ? archive : archive with { Copies = copies.ToImmutable().SetItems(archive.Copies.Where(copy => copy.Value > newest)) }, session);
        scanned[chatId] = (reserve, now);
        Show(chatId, new ReserveView(Missing(chatId).Count, false, null));
        return true;
    }

    /// <summary>Архив не запирали, и запасная группа у него та же: её могли завести заново на другом устройстве.</summary>
    private bool IsStill(long chatId, long reserve, int session) => catalog.IsOpen && catalog.Session == session && catalog.Find(chatId)?.ReserveId == reserve;

    /// <summary>Копирует в запасную группу то, чего там ещё нет.</summary>
    /// <returns>Правда, если с некоторыми файлами решили подождать.</returns>
    private async Task<bool> Copy(long chatId, long reserve, int session, CancellationToken stop)
    {
        while (IsStill(chatId, reserve, session))
        {
            var now = time.GetUtcNow();
            var all = Missing(chatId);
            var names = all.Select(file => file.Key).ToHashSet();
            foreach (var name in absent.Keys.Where(name => !names.Contains(name))) absent.TryRemove(name, out _);
            var missing = all.Where(file => now - absent.GetOrAdd(file.Key, now) >= Grace).ToList();
            Show(chatId, new ReserveView(all.Count, false, null));
            if (missing.Count == 0) return all.Count > 0;
            var result = await depot.Copy(chatId, [.. missing.Take(Portion).Select(file => file.Value)], reserve, stop).ConfigureAwait(false);
            if (IsStill(chatId, reserve, session)) Learn(chatId, result.Files, session);
            if (result.Error is { } error) throw error;
            // Ничего не скопировалось: этих сообщений в группе уже нет. Каталог узнает об этом при сверке.
            if (result.Files.Count == 0) return false;
            await Task.Delay(Pause, time, stop).ConfigureAwait(false);
        }
        return false;
    }

    /// <summary>Возвращает то, что пропало из основной группы, а в запасной осталось.</summary>
    private async Task<bool> Return(long chatId, long reserve, int session, CancellationToken stop)
    {
        var now = time.GetUtcNow();
        if (Lost(chatId).Count == 0)
        {
            noticed.TryRemove(chatId, out _);
            if (!tidying.TryGetValue(chatId, out var due)) return false;
            if (now < due) return true;
            if (await synchronizer.Sync(chatId, whole: true, stop).ConfigureAwait(false)) tidying.TryRemove(chatId, out _);
            return false;
        }
        if (now - noticed.GetOrAdd(chatId, now) < Grace) return true;
        // Каталог мог и отстать. Прежде чем что-то возвращать, смотрим саму группу целиком.
        if (!await synchronizer.Sync(chatId, whole: true, stop).ConfigureAwait(false) || !IsStill(chatId, reserve, session)) return false;
        noticed.TryRemove(chatId, out _);
        var items = new HashSet<string>();
        while (IsStill(chatId, reserve, session) && Lost(chatId) is { Count: > 0 } lost)
        {
            var result = await depot.Copy(reserve, [.. lost.Take(Portion).Select(copy => copy.Value)], chatId, stop).ConfigureAwait(false);
            foreach (var file in result.Files)
            {
                synchronizer.Note(chatId, file);
                if (!file.Name.IsCard) items.Add(file.Name.Id);
            }
            var back = result.Files.Select(file => file.Name.ToString()).ToHashSet();
            // Чего не вышло скопировать, того нет и в запасной группе.
            if (result.Error is null) catalog.Change(chatId, archive => archive with { Copies = archive.Copies.RemoveRange(lost.Take(Portion).Select(copy => copy.Key).Where(name => !back.Contains(name))) }, session);
            if (result.Error is { } error) throw error;
            await Task.Delay(Pause, time, stop).ConfigureAwait(false);
        }
        await synchronizer.ReadCards(stop).ConfigureAwait(false);
        tidying[chatId] = time.GetUtcNow() + 2 * Grace;
        if (items.Count > 0) Restored?.Invoke(chatId, items.Count);
        return true;
    }

    /// <summary>Чего ещё нет в запасной группе, от старого к новому.</summary>
    private List<KeyValuePair<string, long>> Missing(long chatId) =>
        catalog.Find(chatId) is not { } archive ? [] : [.. archive.Files.Where(file => !archive.Copies.ContainsKey(file.Key) && !synchronizer.IsBuried(file.Key)).OrderBy(file => file.Value)];

    private List<KeyValuePair<string, long>> Lost(long chatId) =>
        catalog.Find(chatId) is not { } archive ? [] : [.. archive.Copies.Where(copy => !archive.Files.ContainsKey(copy.Key) && !synchronizer.IsBuried(copy.Key)).OrderBy(copy => copy.Value)];

    /// <summary>Удаляет файлы нарочно: сначала запасные копии, потом сами файлы.</summary>
    /// <param name="chatId">Группа.</param>
    /// <param name="names">Имена файлов материала.</param>
    /// <param name="erase">Удаление из основной группы.</param>
    public async Task Forget(long chatId, IReadOnlyCollection<string> names, Func<Task> erase)
    {
        await turn.WaitAsync().ConfigureAwait(false);
        try
        {
            if (catalog.Find(chatId) is { ReserveId: not 0 and var reserve } && await Scan(chatId, reserve, catalog.Session, CancellationToken.None).ConfigureAwait(false) && catalog.Find(chatId) is { } archive)
            {
                var copies = names.Where(archive.Copies.ContainsKey).Select(name => archive.Copies[name]).ToList();
                if (copies.Count > 0) await depot.Delete(reserve, copies).ConfigureAwait(false);
                catalog.Change(chatId, known => known with { Copies = known.Copies.RemoveRange(names) });
            }
            await erase().ConfigureAwait(false);
        }
        finally
        {
            turn.Release();
            Wake();
        }
    }

    /// <summary>Запасную группу только что завели: копировать в неё можно сразу и всё.</summary>
    public async Task Begin(long chatId)
    {
        foreach (var file in catalog.Find(chatId)?.Files.Keys ?? []) absent[file] = DateTimeOffset.MinValue;
        await Look(chatId).ConfigureAwait(false);
        Wake();
    }

    /// <summary>Свежий список запасной группы: он нужен, когда она становится основной.</summary>
    public async Task<bool> Look(long chatId)
    {
        await turn.WaitAsync().ConfigureAwait(false);
        try
        {
            scanned.TryRemove(chatId, out _);
            return catalog.Find(chatId) is { ReserveId: not 0 and var reserve } && await Scan(chatId, reserve, catalog.Session, CancellationToken.None).ConfigureAwait(false);
        }
        finally
        {
            turn.Release();
        }
    }

    private Archive? OwnerOf(long reserve) => catalog.All.FirstOrDefault(archive => archive.ReserveId == reserve);

    private void Learn(long chatId, IReadOnlyCollection<StoredFile> files, int? session = null)
    {
        if (files.Count > 0) catalog.Change(chatId, archive => archive with { Copies = archive.Copies.SetItems(files.Select(file => KeyValuePair.Create(file.Name.ToString(), file.MessageId))) }, session);
    }

    private void Show(long chatId, ReserveView view)
    {
        if (ViewOf(chatId) == view) return;
        views[chatId] = view;
        Interlocked.Increment(ref version);
    }
}
