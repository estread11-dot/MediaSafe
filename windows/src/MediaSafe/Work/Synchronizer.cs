using System.Collections.Concurrent;
using System.Collections.Immutable;
using MediaSafe.Crypto;
using MediaSafe.Storage;
using MediaSafe.Telegram;
using MediaSafe.Vault;

namespace MediaSafe.Work;

/// <summary>Как идёт чтение архива.</summary>
/// <param name="Left">Сколько карточек ещё не прочитано.</param>
/// <param name="Total">Сколько карточек известно.</param>
public sealed record SyncView(bool IsBusy, int Left, int Total);

/// <summary>
/// Держит каталог в согласии с группой: читает новые карточки, а на новом устройстве восстанавливает по ним
/// весь архив. Сами материалы при этом не скачиваются.
/// </summary>
public sealed class Synchronizer
{
    /// <summary>По столько карточек скачивается сразу.</summary>
    private const int AtOnce = 6;

    private readonly Catalog catalog;
    private readonly KeyStore keys;
    private readonly IDepot depot;
    private readonly Cache cache;
    private readonly ConcurrentDictionary<long, ImmutableHashSet<string>> unread = new();
    private readonly ConcurrentDictionary<string, bool> foreign = new();

    /// <summary>
    /// Материалы, которые пользователь удалил, и их файлы. Ни запоздалая весть об отправке, ни правка с другого
    /// устройства не должны их вернуть.
    /// </summary>
    private readonly ConcurrentDictionary<string, bool> buried = new();

    /// <summary>Лишние копии файлов: группа и сообщение, а значение — имя файла.</summary>
    private readonly ConcurrentDictionary<(long Chat, long Message), string> doubles = new();

    /// <summary>Удаления в выбранных группах, о которых стало известно при запертом архиве.</summary>
    private readonly ConcurrentDictionary<long, ImmutableHashSet<long>> missed = new();

    private readonly SemaphoreSlim turn = new(1, 1);
    private int busy;

    public Synchronizer(Catalog catalog, KeyStore keys, IDepot depot, Cache cache)
    {
        (this.catalog, this.keys, this.depot, this.cache) = (catalog, keys, depot, cache);
        depot.Arrived += Note;
        depot.Vanished += Forget;
        catalog.Closed += () =>
        {
            unread.Clear();
            foreign.Clear();
        };
    }

    /// <summary>Есть карточки, которые пора прочитать.</summary>
    public event Action? Noted;

    /// <summary>В группу всё-таки пришёл файл материала, который пользователь уже удалил.</summary>
    public event Action<long, long>? Returned;

    /// <summary>Из группы стёрли оригиналы: скорее всего, материалы удалили на другом устройстве.</summary>
    public event Action<long, IReadOnlySet<string>>? OriginalsGone;

    public SyncView View
    {
        get
        {
            var (isBusy, left) = (Volatile.Read(ref busy) > 0, unread.Values.Sum(names => names.Count));
            // Окно спрашивает об этом несколько раз в секунду, а пересчитывать весь каталог стоит, только пока он читается.
            return new SyncView(isBusy, left, isBusy && left > 0 ? catalog.All.Sum(archive => archive.Files.Keys.Count(name => name.EndsWith(".msc", StringComparison.Ordinal))) : 0);
        }
    }

    /// <summary>Сколько карточек не открылось этим ключом: их записал кто-то с другим архивом, или они испорчены.</summary>
    public int Unreadable => foreign.Count;

    /// <summary>Файл появился в группе: его отправила эта программа или другое устройство.</summary>
    public void Note(long chatId, StoredFile file) => Note(chatId, file, null);

    private void Note(long chatId, StoredFile file, int? session)
    {
        var name = file.Name.ToString();
        if (buried.ContainsKey(name))
        {
            Returned?.Invoke(chatId, file.MessageId);
            return;
        }
        if (catalog.Find(chatId) is not { } archive) return;
        // Два устройства могли вернуть из запасной группы одно и то же. Каждое считает настоящей копию, которая пришла
        // раньше, а о второй помнит, чтобы при удалении материала не осталось и её.
        if (archive.Files.TryGetValue(name, out var twin) && twin != file.MessageId) doubles[(chatId, Math.Max(twin, file.MessageId))] = name;
        catalog.Change(chatId, known => known with { Files = known.Files.SetItem(name, Math.Min(known.Files.GetValueOrDefault(name, file.MessageId), file.MessageId)) }, session);
        if (!file.Name.IsCard) return;
        unread.AddOrUpdate(chatId, _ => [name], (_, names) => names.Add(name));
        Noted?.Invoke();
    }

    /// <summary>Лишние копии этих файлов.</summary>
    public IEnumerable<long> DoublesOf(long chatId, IReadOnlySet<string> names) => [.. doubles.Where(copy => copy.Key.Chat == chatId && names.Contains(copy.Value)).Select(copy => copy.Key.Message)];

    /// <summary>Файл удалённого материала: возвращать его нельзя.</summary>
    public bool IsBuried(string name) => buried.ContainsKey(name);

    /// <summary>Этот материал со всеми его файлами удалил сам пользователь.</summary>
    public void Bury(string item, IEnumerable<string> names)
    {
        foreach (var name in names.Append(item)) buried[name] = true;
    }

    /// <summary>Архив сейчас запрут. Какие группы выбраны, надо знать и после этого: в них могут что-то удалить.</summary>
    public void Rest()
    {
        missed.Clear();
        foreach (var archive in catalog.All) missed[archive.ChatId] = [];
    }

    /// <summary>Сообщения удалили из группы, возможно, с другого устройства.</summary>
    private void Forget(long chatId, IReadOnlyList<long> messages)
    {
        if (catalog.Find(chatId) is null)
        {
            // Об остальных чатах помнить незачем.
            if (missed.TryGetValue(chatId, out var known)) missed.TryUpdate(chatId, known.Union(messages), known);
            return;
        }
        var gone = messages.ToHashSet();
        Lose(chatId, archive => [.. archive.Files.Where(file => gone.Contains(file.Value)).Select(file => file.Key)], null);
    }

    /// <summary>Забывает файлы, которых в группе больше нет, и всё, что на них держалось.</summary>
    private void Lose(long chatId, Func<Archive, IReadOnlyCollection<string>> which, int? session)
    {
        IReadOnlyCollection<string> names = [];
        catalog.Change(chatId, archive => Without(archive, names = which(archive)), session);
        var originals = names.Select(DocName.Parse).Where(name => name is { IsCard: false }).Select(name => name!.Value.Id).ToHashSet();
        if (originals.Count > 0) OriginalsGone?.Invoke(chatId, originals);
    }

    private static Archive Without(Archive archive, IReadOnlyCollection<string> names)
    {
        if (names.Count == 0) return archive;
        var lost = names.ToHashSet();
        return archive with
        {
            Files = archive.Files.RemoveRange(lost),
            Items = archive.Items.RemoveRange(archive.Items.Where(item => lost.Contains(item.Value.File)).Select(item => item.Key)),
            Categories = archive.Categories.RemoveRange(archive.Categories.Where(item => lost.Contains(item.Value.File)).Select(item => item.Key)),
        };
    }

    /// <summary>Догоняет группу: сначала новое, потом то, до чего ещё не дошли.</summary>
    /// <param name="chatId">Группа.</param>
    /// <param name="whole">Просмотреть всю группу и заметить, что из неё удалили, пока программа не работала.</param>
    /// <param name="stop">Прекратить.</param>
    /// <returns>Ложь, если архив за это время запирали. Тогда просмотренное забыто, и начинать надо сначала.</returns>
    public async Task<bool> Sync(long chatId, bool whole, CancellationToken stop)
    {
        await turn.WaitAsync(stop).ConfigureAwait(false);
        Interlocked.Increment(ref busy);
        try
        {
            var session = catalog.Session;
            if (catalog.Find(chatId) is not { } archive) return true;
            var seen = new HashSet<string>();
            var arrived = new Dictionary<string, DateTimeOffset>();
            var places = new Dictionary<string, (long Message, long Size)>();
            var extra = new List<long>();
            var newest = 0L;
            var from = 0L;
            while (true)
            {
                stop.ThrowIfCancellationRequested();
                var page = await depot.Page(chatId, from).ConfigureAwait(false);
                // Страница, пришедшая после блокировки, никуда не попала. Считать группу просмотренной нельзя.
                if (!catalog.IsOpen || catalog.Session != session) return false;
                newest = Math.Max(newest, page.Newest);
                foreach (var file in page.Files)
                {
                    seen.Add(file.Name.ToString());
                    if (file.Name is { IsCard: false, Part: 0 }) arrived[file.Name.Id] = file.Date;
                    // Два устройства могли вернуть из запасной группы одно и то же. Лишнюю копию при удалении материала
                    // никто бы не вспомнил, поэтому остаётся одна: та, что пришла раньше.
                    if (places.TryGetValue(file.Name.ToString(), out var twin) && twin.Size == file.Size) extra.Add(Math.Max(twin.Message, file.MessageId));
                    places[file.Name.ToString()] = (Math.Min(places.GetValueOrDefault(file.Name.ToString(), (long.MaxValue, 0)).Message, file.MessageId), file.Size);
                    if (!archive.Files.ContainsKey(file.Name.ToString())) Note(chatId, file, session);
                }
                var oldest = page.Files.Select(file => file.MessageId).DefaultIfEmpty(page.Next).Min();
                if (page.Next == 0) break;
                from = page.Next;
                // Дошли до знакомого места. Если дальше всё уже просмотрено, на этом можно закончить.
                if (!whole && archive.IsComplete && oldest <= archive.Newest) break;
            }
            if (whole || !archive.IsComplete)
            {
                Lose(chatId, known => [.. known.Files.Keys.Where(name => !seen.Contains(name) && archive.Files.ContainsKey(name))], session);
                // Прежнее сообщение могли удалить, а файл вернулся уже в новом.
                catalog.Change(chatId, known => places.Where(place => known.Files.TryGetValue(place.Key, out var message) && message != place.Value.Message).ToList() is { Count: > 0 } moved
                    ? known with { Files = known.Files.SetItems(moved.Select(place => KeyValuePair.Create(place.Key, place.Value.Message))) } : known, session);
            }
            catalog.Change(chatId, known => known.Dated(arrived) with { Newest = Math.Max(known.Newest, newest), IsComplete = true }, session);
            if (!catalog.IsOpen || catalog.Session != session) return false;
            if (extra.Count > 0)
            {
                await depot.Delete(chatId, extra).ConfigureAwait(false);
                foreach (var message in extra) doubles.TryRemove((chatId, message), out var _);
            }
            Remind(chatId);
        }
        finally
        {
            Interlocked.Decrement(ref busy);
            turn.Release();
        }
        await ReadCards(stop).ConfigureAwait(false);
        return true;
    }

    /// <summary>Карточки, которые известны по именам, но не прочитаны: чтение могло оборваться.</summary>
    private void Remind(long chatId)
    {
        if (catalog.Find(chatId) is not { } archive) return;
        var read = archive.Items.Values.Select(item => item.File).Concat(archive.Categories.Values.Select(item => item.File)).Concat(archive.Old.Keys).Append(archive.Reserve?.File ?? "").ToHashSet();
        var left = archive.Files.Keys.Where(name => name.EndsWith(".msc", StringComparison.Ordinal) && !read.Contains(name) && !foreign.ContainsKey(name)).ToImmutableHashSet();
        unread[chatId] = left;
    }

    /// <summary>
    /// Вспоминает то, что случилось при запертом архиве: что из групп удалили и что стоит в очереди. Программа
    /// могла и закрыться раньше, чем записала каталог.
    /// </summary>
    public void Recall(Outbox outbox)
    {
        foreach (var (chatId, messages) in missed.ToArray()) Forget(chatId, [.. messages]);
        missed.Clear();
        if (keys.Lease() is not { } key) return;
        using (key)
            foreach (var shipment in outbox.Items)
                foreach (var file in shipment.Files)
                {
                    if (DocName.Parse(file.Name) is not { IsCard: true } name || outbox.Find(name) is not { } path) continue;
                    try
                    {
                        if (CardFile.Unpack(File.ReadAllBytes(path), name, key.For(KeyPurpose.Card)) is { } card) catalog.Change(shipment.ChatId, archive => archive.With(card.Card, file.Name));
                    }
                    catch (Exception e) when (e is SealBrokenException or IOException or UnauthorizedAccessException)
                    {
                        ErrorLog.Write("Карточка из очереди", e);
                    }
                }
    }

    /// <summary>Скачивает и открывает непрочитанные карточки.</summary>
    public async Task ReadCards(CancellationToken stop)
    {
        await turn.WaitAsync(stop).ConfigureAwait(false);
        Interlocked.Increment(ref busy);
        try
        {
            TdError? trouble = null;
            foreach (var (chatId, names) in unread.ToArray())
                await Parallel.ForEachAsync(names, new ParallelOptions { MaxDegreeOfParallelism = AtOnce, CancellationToken = stop }, async (name, _) =>
                {
                    try
                    {
                        await ReadCard(chatId, name, stop).ConfigureAwait(false);
                    }
                    catch (TdError e) when (e.Code == 0 || Refusal.Of(e).Reason is RefusalReason.Rejected)
                    {
                        // Одна карточка не скачивается. Остальным это мешать не должно, а к ней вернёмся позже.
                        trouble = e;
                    }
                }).ConfigureAwait(false);
            if (trouble is not null) throw trouble;
        }
        finally
        {
            Interlocked.Decrement(ref busy);
            turn.Release();
        }
    }

    private async Task ReadCard(long chatId, string file, CancellationToken stop)
    {
        var name = DocName.Parse(file)!.Value;
        var message = catalog.Find(chatId)?.Files.GetValueOrDefault(file) ?? 0;
        if (await Fetch(chatId, name, stop).ConfigureAwait(false) is not { } data)
        {
            // Сообщение уже удалили, или на месте карточки лежит что-то огромное. При следующей сверке посмотрим снова.
            unread.AddOrUpdate(chatId, _ => [], (_, names) => names.Remove(file));
            return;
        }
        if (keys.Key is not { } archiveKey) return;
        try
        {
            var card = CardFile.Unpack(data, name, archiveKey.For(KeyPurpose.Card));
            // Незнакомую карточку помним по имени, чтобы не скачивать её каждый раз. А пока карточка читалась,
            // материал могли удалить, и вернуть его она не должна.
            bool IsBuried() => buried.ContainsKey(file) || card is { } known && buried.ContainsKey(known.Card.Id);
            catalog.Change(chatId, archive => IsBuried() ? archive with { Files = archive.Files.Remove(file) } : card is { } known ? archive.With(known.Card, file) : archive with { Old = archive.Old.SetItem(file, "") });
            if (IsBuried())
            {
                // По этому имени страховка узнает, что и её копия не нужна.
                buried[file] = true;
                Returned?.Invoke(chatId, message);
            }
        }
        catch (SealBrokenException)
        {
            cache.Discard(name, 0);
            foreign[file] = true;
        }
        catch (ObjectDisposedException)
        {
            // Архив заперли, пока карточка скачивалась.
            return;
        }
        unread.AddOrUpdate(chatId, _ => [], (_, names) => names.Remove(file));
    }

    /// <summary>Миниатюра материала или картинка категории. Пустая, если её нет.</summary>
    public async Task<byte[]> ThumbOf(long chatId, string file, CancellationToken stop) => (await Unpack(chatId, file, stop).ConfigureAwait(false))?.Thumb ?? [];

    private async Task<(Card Card, byte[] Thumb)?> Unpack(long chatId, string file, CancellationToken stop)
    {
        var name = DocName.Parse(file)!.Value;
        try
        {
            return await Fetch(chatId, name, stop).ConfigureAwait(false) is { } data && keys.Key is { } key ? CardFile.Unpack(data, name, key.For(KeyPurpose.Card)) : null;
        }
        catch (SealBrokenException)
        {
            cache.Discard(name, 0);
            return null;
        }
        catch (ObjectDisposedException)
        {
            return null;
        }
    }

    /// <summary>Карточка из кеша или из Telegram. Null, если сообщения с ней уже нет.</summary>
    public async Task<byte[]?> Fetch(long chatId, DocName name, CancellationToken stop)
    {
        if (cache.Read(name) is { } ready) return ready;
        if (catalog.Find(chatId)?.Files.TryGetValue(name.ToString(), out var message) != true) return null;
        depot.Hold(chatId, message);
        try
        {
            var size = await depot.SizeOf(chatId, message).ConfigureAwait(false);
            if (size is <= 0 or > CardFile.Largest) return null;
            var data = await depot.Read(chatId, message, 0, (int)size, stop).ConfigureAwait(false);
            cache.Write(name, data);
            return data;
        }
        catch (TdError e) when (e.Code == 404)
        {
            return null;
        }
        finally
        {
            await depot.Release(chatId, message).ConfigureAwait(false);
        }
    }
}
