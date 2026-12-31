using System.Collections.Concurrent;
using System.Text.Json;
using System.Text.Json.Nodes;
using MediaSafe.Storage;
using MediaSafe.Vault;

namespace MediaSafe.Telegram;

/// <summary>Файл архива, который лежит в группе.</summary>
public sealed record StoredFile(DocName Name, long MessageId, long Size, DateTimeOffset Date);

/// <summary>Страница списка файлов, от новых к старым.</summary>
/// <param name="Files">Файлы архива на этой странице. Чужие в неё не попадают.</param>
/// <param name="Newest">Самое новое сообщение на странице, ноль — страница пуста.</param>
/// <param name="Next">С какого сообщения продолжать. Ноль — дальше ничего нет.</param>
public sealed record StoredPage(IReadOnlyList<StoredFile> Files, long Newest, long Next);

/// <summary>Чем закончилась отправка.</summary>
public abstract record SendResult
{
    /// <summary>Telegram подтвердил: сообщение с файлом есть в группе.</summary>
    public sealed record Sent(long MessageId, long StoredSize) : SendResult;

    public sealed record Refused(Refusal Refusal) : SendResult;

    /// <summary>Сеанс оборвался, и чем всё кончилось, неизвестно. Перед повтором надо поискать файл в группе.</summary>
    public sealed record Unknown : SendResult;

    /// <summary>Файл стал не нужен, и отправку отменили.</summary>
    public sealed record Dropped : SendResult;
}

/// <summary>Что скопировалось из одной группы в другую.</summary>
/// <param name="Files">Новые сообщения.</param>
/// <param name="Error">Почему скопировалось не всё. Null, если остальных сообщений просто уже нет.</param>
public sealed record CopyResult(IReadOnlyList<StoredFile> Files, TdError? Error);

/// <summary>Хранилище шифротекста. Что внутри файлов, оно не знает.</summary>
public interface IDepot
{
    /// <param name="chatId">Группа.</param>
    /// <param name="path">Зашифрованный файл.</param>
    /// <param name="progress">Сколько байт уже ушло.</param>
    /// <param name="drop">Файл больше не нужен: его удалили, пока он уходил.</param>
    /// <param name="stop">Программа закрывается.</param>
    Task<SendResult> Send(long chatId, string path, Action<long> progress, CancellationToken drop, CancellationToken stop);

    /// <summary>Файлы архива от новых к старым.</summary>
    Task<StoredPage> Page(long chatId, long from);

    /// <summary>Ищет файл, отправка которого оборвалась. Имена случайные, поэтому ошибиться нельзя.</summary>
    Task<StoredFile?> Find(long chatId, DocName name, DateTimeOffset since);

    /// <summary>Есть ли в группе все эти сообщения с файлами.</summary>
    Task<bool> Has(long chatId, IReadOnlyCollection<long> messages);

    /// <summary>Файл понадобился. Пока его держит хоть кто-то, временная копия не стирается.</summary>
    void Hold(long chatId, long messageId);

    /// <summary>Размер файла в сообщении.</summary>
    Task<long> SizeOf(long chatId, long messageId);

    /// <summary>Читает кусок файла прямо из Telegram, не скачивая остальное.</summary>
    /// <param name="chatId">Группа.</param>
    /// <param name="messageId">Сообщение с файлом.</param>
    /// <param name="offset">С какого места.</param>
    /// <param name="count">Сколько.</param>
    /// <param name="stop">Прекратить.</param>
    /// <param name="isQuiet">Про запас: всё, что нужно сейчас, скачивается раньше.</param>
    Task<byte[]> Read(long chatId, long messageId, long offset, int count, CancellationToken stop, bool isQuiet = false);

    /// <summary>Файл больше не нужен тому, кто его держал. После последнего стирается временная копия, которую оставила себе библиотека.</summary>
    Task Release(long chatId, long messageId);

    Task Delete(long chatId, IReadOnlyCollection<long> messages);

    /// <summary>Копирует сообщения с файлами в другую группу. Это делает сам Telegram, заново ничего не загружается.</summary>
    /// <param name="from">Откуда.</param>
    /// <param name="messages">Не больше ста.</param>
    /// <param name="to">Куда.</param>
    /// <param name="stop">Не ждать подтверждений.</param>
    Task<CopyResult> Copy(long from, IReadOnlyCollection<long> messages, long to, CancellationToken stop);

    /// <summary>В группе появился файл архива: его прислало другое устройство.</summary>
    event Action<long, StoredFile>? Arrived;

    /// <summary>Сообщения удалили из группы.</summary>
    event Action<long, IReadOnlyList<long>>? Vanished;
}

/// <summary>
/// Складывает зашифрованные файлы в группу и достаёт их оттуда через TDLib. Библиотека сама режет большой
/// файл на части и после обрыва продолжает с того места, где остановилась.
/// </summary>
public sealed class Depot : IDepot
{
    /// <summary>Часы компьютера могут врать на несколько минут.</summary>
    private static readonly TimeSpan ClockSlack = TimeSpan.FromMinutes(10);

    /// <summary>Копия внутри Telegram появляется за секунду. Дольше ждать стоит, только если пропала связь.</summary>
    private static readonly TimeSpan CopyTime = TimeSpan.FromMinutes(1);

    private sealed record Outcome(JsonElement? Message, TdError? Error, double RetryAfter);

    /// <summary>
    /// Библиотека качает файл одним потоком: новый запрос обрывает прежний. Видео могут и смотреть, и
    /// сохранять одновременно, поэтому к каждому файлу стоит очередь.
    /// </summary>
    private sealed class Line
    {
        public readonly SemaphoreSlim Turn = new(1, 1);
        public int Users;
    }

    private readonly TdClient td;
    private readonly Account account;
    private readonly Chats chats;
    private readonly TimeSpan stall;
    private readonly ConcurrentDictionary<(long Chat, long Message), Outcome> outcomes = new();

    /// <summary>Отменённые отправки. Если такой файл всё-таки дойдёт, из группы его надо убрать.</summary>
    private readonly ConcurrentDictionary<(long Chat, long Message), bool> dropped = new();

    private readonly ConcurrentDictionary<int, long> uploaded = new();
    private readonly ConcurrentDictionary<(long Chat, long Message), (int Id, long Size)> files = new();
    private readonly ConcurrentDictionary<(long Chat, long Message), Line> lines = new();

    /// <summary>Срабатывает, когда пришло хоть что-то новое: ответ, продвижение или перемена связи.</summary>
    private volatile TaskCompletionSource news = NewSignal();

    public Depot(TdClient td, Account account, Chats chats, TimeSpan? stall = null)
    {
        (this.td, this.account, this.chats) = (td, account, chats);
        this.stall = stall ?? TimeSpan.FromMinutes(5);
        td.On("updateMessageSendSucceeded", update => Settle(update, error: null));
        td.On("updateMessageSendFailed", update => Settle(update, update.Obj("error")));
        td.On("updateFile", update =>
        {
            if (update.Obj("file") is not { } file || file.Obj("remote") is not { } remote) return;
            uploaded[file.Int("id")] = remote.Long("uploaded_size");
            Announce();
        });
        td.On("updateNewMessage", update =>
        {
            if (update.Obj("message") is { } message && message.IsOnServer() && Stored(message) is { } file) Arrived?.Invoke(message.Long("chat_id"), file);
        });
        td.On("updateDeleteMessages", update =>
        {
            // Библиотека так же сообщает и о том, что просто забыла сообщение у себя.
            if (update.Bool("is_permanent") && !update.Bool("from_cache")) Vanished?.Invoke(update.Long("chat_id"), [.. update.List("message_ids").Select(id => id.GetInt64())]);
        });
        account.State.Changed += state =>
        {
            // Номера файлов живут до закрытия сеанса: в следующем под ними окажутся другие.
            if (state is not SignIn.Ready) files.Clear();
            Announce();
        };
        account.Online.Changed += _ => Announce();
    }

    public event Action<long, StoredFile>? Arrived;
    public event Action<long, IReadOnlyList<long>>? Vanished;

    private void Settle(JsonElement update, JsonElement? error)
    {
        var message = update.Obj("message");
        var wait = message?.Obj("sending_state")?.Double("retry_after") ?? 0;
        // Временные номера сообщений в разных чатах бывают одинаковыми, поэтому рядом всегда номер чата.
        var (chat, old) = (message?.Long("chat_id") ?? 0, update.Long("old_message_id"));
        if (dropped.TryRemove((chat, old), out _))
        {
            if (error is null) Delete(chat, [message!.Value.Long("id")]).Watch("Отмена отправки");
            return;
        }
        outcomes[(chat, old)] = error is { } refusal
            ? new Outcome(null, new TdError(refusal.Int("code"), refusal.Str("message")), wait)
            : new Outcome(message, null, 0);
        Announce();
    }

    /// <summary>Отказ «такой группы нет» после этого значит, что её и правда нет, а не что список чатов ещё не загружен.</summary>
    private async Task Meet(long chatId)
    {
        if (!await chats.Know(chatId).ConfigureAwait(false)) throw new TdError(400, "Chat not found");
    }

    public async Task<SendResult> Send(long chatId, string path, Action<long> progress, CancellationToken drop, CancellationToken stop)
    {
        uploaded.Clear();
        // Размер узнаём до отправки: пока Telegram отвечает, материал могут удалить вместе с этим файлом, и ошибка
        // посреди дела оставила бы отправку без присмотра.
        var file = new FileInfo(path);
        if (!file.Exists) return new SendResult.Dropped();
        var size = file.Length;
        JsonElement message;
        try
        {
            await Meet(chatId).ConfigureAwait(false);
            message = await td.Call("sendMessage",
                ("chat_id", chatId),
                ("options", Td.Make("messageSendOptions", ("disable_notification", true))),
                // Telegram не должен угадывать, что внутри, и тем более делать миниатюру.
                ("input_message_content", Td.Make("inputMessageDocument",
                    ("document", Td.Make("inputDocument", ("document", Td.LocalFile(path)), ("disable_content_type_detection", true)))))).ConfigureAwait(false);
        }
        catch (TdError e)
        {
            return new SendResult.Refused(Refusal.Of(e));
        }
        return await Follow(chatId, message.Long("id"), FileOf(message)?.Int("id") ?? 0, size, progress, drop, stop).ConfigureAwait(false);
    }

    private async Task<SendResult> Follow(long chatId, long messageId, int fileId, long size, Action<long> progress, CancellationToken drop, CancellationToken stop)
    {
        await using var first = stop.Register(Announce);
        await using var second = drop.Register(Announce);
        long seen = -1;
        var quietSince = DateTime.UtcNow;
        while (true)
        {
            // Сигнал берём до проверок: всё, что случится после них, мы не пропустим.
            var signal = news.Task;
            if (outcomes.TryRemove((chatId, messageId), out var outcome))
                return outcome.Error is { } error ? new SendResult.Refused(Refusal.Of(error, outcome.RetryAfter)) : new SendResult.Sent(outcome.Message!.Value.Long("id"), FileOf(outcome.Message.Value)?.Long("size") ?? 0);
            if (drop.IsCancellationRequested) return await Drop(chatId, messageId).ConfigureAwait(false);
            // Программа закрывается. Отправку не отменяем: дошёл ли файл, в следующий раз покажет сама группа.
            if (account.State.Value is not SignIn.Ready || stop.IsCancellationRequested) return new SendResult.Unknown();

            var now = uploaded.GetValueOrDefault(fileId);
            if (now != seen || !account.Online.Value)
            {
                quietSince = DateTime.UtcNow;
                if (now != seen) progress(Math.Min(size, seen = now));
            }
            var left = stall - (DateTime.UtcNow - quietSince);
            if (left <= TimeSpan.Zero)
            {
                // Связь есть, а дело стоит. Начинаем новый сеанс и смотрим в самой группе.
                await account.Restart().ConfigureAwait(false);
                return new SendResult.Unknown();
            }
            await Task.WhenAny(signal, Task.Delay(left, CancellationToken.None)).ConfigureAwait(false);
        }
    }

    /// <summary>Удаление неотправленного сообщения отменяет и саму отправку. Если оно успело уйти, исчезнет из группы.</summary>
    private async Task<SendResult> Drop(long chatId, long messageId)
    {
        dropped[(chatId, messageId)] = true;
        try
        {
            await Delete(chatId, [messageId]).ConfigureAwait(false);
            // Файл мог дойти мигом раньше, и тогда у сообщения уже другой номер.
            if (outcomes.TryRemove((chatId, messageId), out var outcome) && outcome.Message is { } sent) await Delete(chatId, [sent.Long("id")]).ConfigureAwait(false);
        }
        catch (TdError e)
        {
            ErrorLog.Write("Отмена отправки", e);
        }
        return new SendResult.Dropped();
    }

    public async Task<StoredPage> Page(long chatId, long from)
    {
        await Meet(chatId).ConfigureAwait(false);
        var answer = await td.Call("searchChatMessages",
            ("chat_id", chatId), ("query", ""), ("from_message_id", from), ("offset", 0), ("limit", 100),
            ("filter", Td.Make("searchMessagesFilterDocument"))).ConfigureAwait(false);
        var messages = answer.List("messages").ToList();
        return new StoredPage([.. messages.Where(message => message.IsOnServer()).Select(Stored).OfType<StoredFile>()],
            messages.Select(message => message.Long("id")).DefaultIfEmpty().Max(), answer.Long("next_from_message_id"));
    }

    public async Task<StoredFile?> Find(long chatId, DocName name, DateTimeOffset since)
    {
        for (var from = 0L; ;)
        {
            var page = await Page(chatId, from).ConfigureAwait(false);
            if (page.Files.FirstOrDefault(file => file.Name == name) is { } found) return found;
            if (page.Next == 0 || page.Files.Any(file => file.Date < since - ClockSlack)) return null;
            from = page.Next;
        }
    }

    public async Task<bool> Has(long chatId, IReadOnlyCollection<long> messages)
    {
        await Meet(chatId).ConfigureAwait(false);
        foreach (var portion in messages.Chunk(100))
        {
            // На месте удалённого сообщения Telegram возвращает пустоту.
            var answer = await td.Call("getMessages", ("chat_id", chatId), ("message_ids", new JsonArray([.. portion.Select(id => (JsonNode)id)]))).ConfigureAwait(false);
            if (answer.List("messages").Count(message => FileOf(message) is not null) < portion.Length) return false;
        }
        return true;
    }

    public async Task<long> SizeOf(long chatId, long messageId) => (await FileIn(chatId, messageId).ConfigureAwait(false)).Size;

    private Line LineOf(long chatId, long messageId) => lines.GetOrAdd((chatId, messageId), _ => new Line());

    public void Hold(long chatId, long messageId) => Interlocked.Increment(ref LineOf(chatId, messageId).Users);

    public async Task<byte[]> Read(long chatId, long messageId, long offset, int count, CancellationToken stop, bool isQuiet = false)
    {
        var line = LineOf(chatId, messageId);
        await line.Turn.WaitAsync(stop).ConfigureAwait(false);
        try
        {
            var (file, _) = await FileIn(chatId, messageId).WaitAsync(stop).ConfigureAwait(false);
            await td.Call("downloadFile", ("file_id", file), ("priority", isQuiet ? 1 : 16), ("offset", offset), ("limit", count), ("synchronous", true)).WaitAsync(stop).ConfigureAwait(false);
            var part = await td.Call("readFilePart", ("file_id", file), ("offset", offset), ("count", count)).WaitAsync(stop).ConfigureAwait(false);
            var data = Convert.FromBase64String(part.Str("data"));
            return data.Length == count ? data : throw new TdError(0, "Файл пришёл не целиком");
        }
        finally
        {
            line.Turn.Release();
        }
    }

    public async Task Release(long chatId, long messageId)
    {
        var line = LineOf(chatId, messageId);
        if (Interlocked.Decrement(ref line.Users) > 0) return;
        await line.Turn.WaitAsync().ConfigureAwait(false);
        try
        {
            // Пока ждали, файл мог понадобиться кому-то ещё.
            if (Volatile.Read(ref line.Users) > 0 || !files.TryGetValue((chatId, messageId), out var file)) return;
            await td.Call("deleteFile", ("file_id", file.Id)).ConfigureAwait(false);
        }
        catch (TdError)
        {
            // Копия зашифрована, так что может и полежать. Её сотрёт общая уборка.
        }
        finally
        {
            line.Turn.Release();
        }
    }

    public async Task Delete(long chatId, IReadOnlyCollection<long> messages)
    {
        await Meet(chatId).ConfigureAwait(false);
        foreach (var portion in messages.Chunk(100))
            await td.Call("deleteMessages", ("chat_id", chatId), ("message_ids", new JsonArray([.. portion.Select(id => (JsonNode)id)])), ("revoke", true)).ConfigureAwait(false);
    }

    public async Task<CopyResult> Copy(long from, IReadOnlyCollection<long> messages, long to, CancellationToken stop)
    {
        await Meet(from).ConfigureAwait(false);
        await Meet(to).ConfigureAwait(false);
        // Копировать библиотека умеет только сообщения, которые уже видела, и только по порядку.
        var known = await td.Call("getMessages", ("chat_id", from), ("message_ids", new JsonArray([.. messages.Order().Select(id => (JsonNode)id)]))).ConfigureAwait(false);
        var ready = known.List("messages").Where(message => FileOf(message) is not null).Select(message => message.Long("id")).Order().ToList();
        if (ready.Count == 0) return new CopyResult([], null);
        var answer = await td.Call("forwardMessages",
            ("chat_id", to), ("from_chat_id", from), ("message_ids", new JsonArray([.. ready.Select(id => (JsonNode)id)])),
            ("options", Td.Make("messageSendOptions", ("disable_notification", true))), ("send_copy", true), ("remove_caption", true)).ConfigureAwait(false);
        var copied = new List<StoredFile>();
        TdError? error = null;
        foreach (var message in answer.List("messages").Where(message => message.ValueKind == JsonValueKind.Object))
        {
            if (message.IsOnServer())
            {
                if (Stored(message) is { } here) copied.Add(here);
                continue;
            }
            if (await Settled(to, message.Long("id"), stop).ConfigureAwait(false) is not { } outcome)
            {
                // Чем кончилось, неизвестно. Покажет сама группа, когда её просмотрят снова.
                error ??= new TdError(0, "Нет ответа");
                break;
            }
            if (outcome.Error is { } refusal) error ??= refusal;
            else if (outcome.Message is { } sent && Stored(sent) is { } file) copied.Add(file);
        }
        return new CopyResult(copied, error);
    }

    /// <summary>Ждёт, пока Telegram подтвердит сообщение. Null, если не дождались.</summary>
    private async Task<Outcome?> Settled(long chatId, long messageId, CancellationToken stop)
    {
        await using var _ = stop.Register(Announce);
        var since = DateTime.UtcNow;
        while (true)
        {
            var signal = news.Task;
            if (outcomes.TryRemove((chatId, messageId), out var outcome)) return outcome;
            var left = CopyTime - (DateTime.UtcNow - since);
            if (account.State.Value is not SignIn.Ready || stop.IsCancellationRequested || left <= TimeSpan.Zero) return null;
            await Task.WhenAny(signal, Task.Delay(left, CancellationToken.None)).ConfigureAwait(false);
        }
    }

    private async Task<(int Id, long Size)> FileIn(long chatId, long messageId)
    {
        if (files.TryGetValue((chatId, messageId), out var known)) return known;
        await Meet(chatId).ConfigureAwait(false);
        var message = await td.Call("getMessage", ("chat_id", chatId), ("message_id", messageId)).ConfigureAwait(false);
        return files[(chatId, messageId)] = FileOf(message) is { } file ? (file.Int("id"), file.Long("size")) : throw new TdError(404, "Not Found");
    }

    private static StoredFile? Stored(JsonElement message)
    {
        if (message.Obj("content") is not { } content || content.Type() != "messageDocument" || content.Obj("document") is not { } document) return null;
        if (DocName.Parse(document.Str("file_name")) is not { } name || document.Obj("document") is not { } file) return null;
        return new StoredFile(name, message.Long("id"), file.Long("size"), DateTimeOffset.FromUnixTimeSeconds(message.Long("date")));
    }

    private static JsonElement? FileOf(JsonElement message) => message.Obj("content")?.Obj("document")?.Obj("document");

    private void Announce() => Interlocked.Exchange(ref news, NewSignal()).TrySetResult();

    private static TaskCompletionSource NewSignal() => new(TaskCreationOptions.RunContinuationsAsynchronously);
}
