using System.Collections.Concurrent;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.Json.Serialization;
using MediaSafe.Telegram;

namespace MediaSafe.Fakes;

public sealed class FakeMessage
{
    public long Id { get; init; }
    public string Name { get; init; } = "";
    public long Size { get; init; }
    public long Date { get; init; }
    public bool Mine { get; init; } = true;
}

public sealed class FakeChat
{
    public long Number { get; init; }
    public string Title { get; set; } = "";
    public bool Channel { get; init; }
    public string Status { get; set; } = "chatMemberStatusCreator";
    public string Address { get; set; } = "";
    public bool Archived { get; set; }
    public int Members { get; set; } = 1;

    /// <summary>Через сколько секунд сообщения стираются сами. Ноль — никогда.</summary>
    public int AutoDelete { get; set; }

    /// <summary>Логотип группы, JPEG.</summary>
    public byte[]? Photo { get; set; }

    /// <summary>Номер последнего сообщения. В каждой группе они считаются отдельно.</summary>
    public long Last { get; set; } = 1000;

    public List<FakeMessage> Messages { get; init; } = [];

    [JsonIgnore] public long ChatId => -1_000_000_000_000 - Number;
}

/// <summary>Что случится с очередной отправкой.</summary>
public abstract record Fate
{
    public sealed record Arrive : Fate;
    public sealed record Refuse(int Code, string Text, double RetryAfter = 0, bool AtOnce = false) : Fate;

    /// <summary>Файл дойдёт, но ответ об этом потеряется.</summary>
    public sealed record LoseAnswer : Fate;

    /// <summary>Загрузка остановится на этом байте.</summary>
    public sealed record StopAt(long Bytes) : Fate;

    /// <summary>Сервер сохранит только начало файла.</summary>
    public sealed record Cut(int Bytes) : Fate;
}

/// <summary>
/// Поддельный сервер Telegram. Всё, что на нём лежит, хранится в папке, поэтому к нему можно подключить и
/// вторую программу, и телефон: папка у них общая, формат тоже.
/// </summary>
public sealed class FakeCloud
{
    private sealed record State(bool SignedIn, List<FakeChat> Chats);

    private static readonly JsonSerializerOptions Plain = new() { PropertyNamingPolicy = JsonNamingPolicy.CamelCase, WriteIndented = true, Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping };

    private readonly string folder;
    private readonly TimeProvider time;

    public FakeCloud(string folder, TimeProvider? time = null)
    {
        (this.folder, this.time) = (folder, time ?? TimeProvider.System);
        Directory.CreateDirectory(Path.Combine(folder, "files"));
        var state = Path.Combine(folder, "server.json");
        if (!File.Exists(state) || JsonSerializer.Deserialize<State>(File.ReadAllText(state), Plain) is not { } saved) return;
        (SignedIn, Chats) = (saved.SignedIn, saved.Chats);
    }

    public Lock Gate { get; } = new();
    public List<FakeChat> Chats { get; } = [];
    public bool SignedIn { get; set; }
    public bool Online { get; set; } = true;
    public string? CloudPassword { get; set; }
    public string Name { get; set; } = "Иван Петров";
    public long BytesPerSecond { get; set; } = long.MaxValue;
    public Func<string, Fate> FateOf { get; set; } = _ => new Fate.Arrive();

    /// <summary>Автоудаление, которое пользователь включил сразу для всех новых групп.</summary>
    public int AutoDeleteForNew { get; set; }

    /// <summary>Сколько идёт скачивание куска.</summary>
    public TimeSpan DownloadTime { get; set; }
    public DateTimeOffset Now => time.GetUtcNow();

    /// <summary>Обои, которые предлагает сервер.</summary>
    public List<FakePaper> Papers { get; } = [];

    /// <summary>Сколько байт каждого файла уже на сервере. Повторная отправка продолжает с этого места.</summary>
    public ConcurrentDictionary<string, long> Parts { get; } = new(StringComparer.OrdinalIgnoreCase);

    /// <summary>Все подключённые программы: каждая узнаёт о том, что сделали другие.</summary>
    public List<FakeTdlib> Devices { get; } = [];

    public FakeChat AddChat(string title, bool channel = false)
    {
        lock (Gate)
        {
            var chat = new FakeChat { Number = 1_000_000 + Chats.Count + 1, Title = title, Channel = channel, AutoDelete = AutoDeleteForNew };
            Chats.Add(chat);
            Save();
            return chat;
        }
    }

    public FakeMessage Accept(FakeChat chat, string path, int cut = 0)
    {
        lock (Gate)
        {
            var id = ++chat.Last << 20;
            var place = PathOf(chat, id);
            using (var source = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete))
            using (var target = File.Create(place))
            {
                source.CopyTo(target, 1 << 20);
                if (cut > 0) target.SetLength(Math.Min(cut, target.Length));
            }
            var message = new FakeMessage { Id = id, Name = Path.GetFileName(path), Size = new FileInfo(place).Length, Date = Now.ToUnixTimeSeconds() };
            chat.Messages.Add(message);
            Parts.TryRemove(path, out _);
            Save();
            return message;
        }
    }

    /// <summary>Копия сообщения в другой группе: файл на сервере тот же, заново его никто не загружал.</summary>
    public FakeMessage Copy(FakeChat from, FakeMessage message, FakeChat to)
    {
        lock (Gate)
        {
            var id = ++to.Last << 20;
            File.Copy(PathOf(from, message.Id), PathOf(to, id));
            var copy = new FakeMessage { Id = id, Name = message.Name, Size = message.Size, Date = Now.ToUnixTimeSeconds() };
            to.Messages.Add(copy);
            Save();
            return copy;
        }
    }

    /// <summary>Отказ, которым сервер отвечает на копирование. Null — копирует.</summary>
    public (int Code, string Text)? CopyRefusal { get; set; }

    public void Delete(FakeChat chat, long id)
    {
        lock (Gate)
        {
            if (chat.Messages.RemoveAll(message => message.Id == id) == 0) return;
            File.Delete(PathOf(chat, id));
            Save();
        }
    }

    public string PathOf(FakeChat chat, long id) => Path.Combine(folder, "files", $"{chat.Number}-{id >> 20}");

    public void Save()
    {
        lock (Gate) File.WriteAllText(Path.Combine(folder, "server.json"), JsonSerializer.Serialize(new State(SignedIn, Chats), Plain));
    }
}

/// <summary>Сверка с официальным описанием TDLib. В учебном режиме программы не нужна.</summary>
public interface ISchemeCheck
{
    void Request(JsonElement request);
    void Update(JsonElement update);
    void Answer(string function, JsonElement answer);
}

/// <summary>Поддельная TDLib, подключённая к поддельному серверу. На каждый запуск программы своя.</summary>
public sealed class FakeTdlib : ITdTransport
{
    private const string Ok = """{"@type":"ok"}""";
    private const int FirstPaperFile = 2_000_000, FirstFaceFile = 3_000_000;

    private readonly FakeCloud cloud;
    private readonly ISchemeCheck? check;
    private readonly BlockingCollection<string> inbox = [];
    private readonly ConcurrentDictionary<long, CancellationTokenSource> flights = new();
    private readonly ConcurrentDictionary<long, bool> met = new();
    private readonly ConcurrentDictionary<int, (FakeChat Chat, FakeMessage Message)> files = new();
    private readonly ConcurrentQueue<(string Function, JsonElement Request)> asked = new();
    private readonly ConcurrentQueue<string> postponed = new();
    private readonly ConcurrentDictionary<int, bool> downloaded = new();
    private readonly ConcurrentDictionary<int, CancellationTokenSource> downloads = new();

    /// <summary>Под какими номерами сервер принял сообщения. Ноль — отправку отменили раньше.</summary>
    private readonly Dictionary<long, long> arrived = [];
    private long lastTemporary;
    private int lastFile;

    /// <summary>Папка, которую программа отвела под скачанное.</summary>
    private string work = "";
    private volatile int client;
    private volatile bool dead;
    private volatile string state = "authorizationStateWaitTdlibParameters";

    public FakeTdlib(FakeCloud cloud, ISchemeCheck? check = null)
    {
        (this.cloud, this.check) = (cloud, check);
        lock (cloud.Gate) cloud.Devices.Add(this);
    }

    /// <summary>Первое расхождение с официальным описанием. Тест обязан убедиться, что его нет.</summary>
    public Exception? Mismatch { get; private set; }

    public IReadOnlyList<string> Asked => [.. asked.Select(item => item.Function)];
    public IReadOnlyList<JsonElement> RequestsOf(string function) => [.. asked.Where(item => item.Function == function).Select(item => item.Request)];

    /// <summary>Сколько байт скачано с сервера.</summary>
    public long Fetched { get; private set; }

    /// <summary>Подменяет ответ на запрос. Null — отвечать как обычно.</summary>
    public Func<JsonElement, string?> Override { get; set; } = _ => null;

    public int Open()
    {
        state = "authorizationStateWaitTdlibParameters";
        met.Clear();
        files.Clear();
        return ++client;
    }

    public string? Receive(double timeoutSeconds) => inbox.TryTake(out var text, TimeSpan.FromSeconds(timeoutSeconds)) ? text : null;

    /// <summary>Программа внезапно закрылась.</summary>
    public void Kill()
    {
        SetState("authorizationStateClosing");
        dead = true;
        lock (cloud.Gate) cloud.Devices.Remove(this);
        foreach (var flight in flights.Values) flight.Cancel();
    }

    public void SetOnline(bool online)
    {
        Update(Td.Make("updateConnectionState", ("state", Td.Make(online ? "connectionStateReady" : "connectionStateWaitingForNetwork"))));
        while (online && postponed.TryDequeue(out var request)) Send(client, request);
    }

    private void SetState(string type, params (string, JsonNode?)[] fields)
    {
        state = type;
        Update(Td.Make("updateAuthorizationState", ("authorization_state", Td.Make(type, fields))));
    }

    public void Send(int from, string request)
    {
        using var document = JsonDocument.Parse(request);
        var message = document.RootElement.Clone();
        // Без связи TDLib не отказывает, а молча ждёт, когда она появится.
        if (!dead && !cloud.Online && message.Type() is "searchChatMessages" or "downloadFile" or "deleteMessages" or "getMessages" or "createNewSupergroupChat" or "getInstalledBackgrounds" or "searchBackground" or "forwardMessages")
        {
            postponed.Enqueue(request);
            return;
        }
        if (!dead)
        {
            asked.Enqueue((message.Type(), message));
            Verify(() => check?.Request(message));
        }
        var answer = dead ? Error(500, "Request aborted") : Override(message) ?? (message.Type() == "downloadFile" && cloud.DownloadTime > TimeSpan.Zero ? DownloadLater(message) : Answer(message));
        if (answer.Length > 0) Reply(message, answer);
    }

    private void Reply(JsonElement message, string answer)
    {
        var reply = (JsonObject)JsonNode.Parse(answer)!;
        if (answer != Ok) Verify(() => check?.Answer(message.Type(), JsonDocument.Parse(answer).RootElement));
        if (message.TryGetProperty("@extra", out var extra)) reply["@extra"] = extra.GetInt64();
        reply["@client_id"] = client;
        inbox.Add(reply.Text());
    }

    /// <summary>Выполняет запрос как обычно и возвращает ответ: тест может что-то сделать, прежде чем отдать его.</summary>
    public string Handle(JsonElement message) => Answer(message);

    private string Answer(JsonElement message)
    {
        switch (message.Type())
        {
            case "getAuthorizationState":
                SetState(state);
                return "";
            case "setTdlibParameters":
                work = message.Str("files_directory");
                Update(Td.Make("updateOption", ("name", "unix_time"), ("value", Td.Make("optionValueInteger", ("value", Td.Int64(cloud.Now.ToUnixTimeSeconds()))))));
                SetOnline(cloud.Online);
                SetState(cloud.SignedIn ? "authorizationStateReady" : "authorizationStateWaitPhoneNumber");
                return Ok;
            case "setAuthenticationPhoneNumber":
                SetState("authorizationStateWaitCode", ("code_info", Td.Make("authenticationCodeInfo", ("phone_number", message.Str("phone_number")), ("type", Td.Make("authenticationCodeTypeTelegramMessage", ("length", 5))))));
                return Ok;
            case "checkAuthenticationCode":
                if (message.Str("code") == "00000") return Error(400, "PHONE_CODE_INVALID");
                if (cloud.CloudPassword is null) return SignIn();
                SetState("authorizationStateWaitPassword", ("password_hint", "любимый город"));
                return Ok;
            case "checkAuthenticationPassword":
                return message.Str("password") == cloud.CloudPassword ? SignIn() : Error(400, "PASSWORD_HASH_INVALID");
            case "logOut" or "destroy":
                cloud.SignedIn = false;
                cloud.Save();
                SetState("authorizationStateLoggingOut");
                SetState("authorizationStateClosed");
                return Ok;
            case "close":
                foreach (var flight in flights.Values) flight.Cancel();
                SetState("authorizationStateClosing");
                SetState("authorizationStateClosed");
                return Ok;
            case "getMe":
                var words = cloud.Name.Split(' ');
                return Td.Make("user", ("id", 777), ("first_name", words[0]), ("last_name", words.Length > 1 ? words[1] : ""), ("phone_number", "79990000001"), ("is_premium", true)).Text();
            case "loadChats":
                var archive = message.Obj("chat_list")?.Type() == "chatListArchive";
                foreach (var chat in Known().Where(chat => chat.Archived == archive)) Announce(chat);
                return Error(404, "Not Found");
            case "getChat":
                return met.ContainsKey(message.Long("chat_id")) && Known().FirstOrDefault(chat => chat.ChatId == message.Long("chat_id")) is { } asked ? Chat(asked).Text() : Error(400, "Chat not found");
            case "getSupergroup":
                return Known().FirstOrDefault(chat => chat.Number == message.Long("supergroup_id")) is { } super ? Supergroup(super).Text() : Error(400, "Supergroup not found");
            case "createNewSupergroupChat":
                var created = cloud.AddChat(message.Str("title"), message.Bool("is_channel"));
                Announce(created);
                return Chat(created).Text();
            case "sendMessage":
                return SendMessage(message);
            case "forwardMessages":
                return Forward(message);
            case "addChatToList":
                if (Find(message.Long("chat_id")) is not { } listed) return Error(400, "Chat not found");
                listed.Archived = message.Obj("chat_list")?.Type() == "chatListArchive";
                cloud.Save();
                return Ok;
            case "setChatTitle":
                if (Find(message.Long("chat_id")) is not { } renamed) return Error(400, "Chat not found");
                renamed.Title = message.Str("title");
                cloud.Save();
                Tell(null, Td.Make("updateChatTitle", ("chat_id", renamed.ChatId), ("title", renamed.Title)));
                return Ok;
            case "searchChatMessages":
                return Search(message);
            case "getMessage":
                if (Find(message.Long("chat_id")) is not { } place) return Error(400, "Chat not found");
                return place.Messages.FirstOrDefault(item => item.Id == message.Long("message_id")) is { } found ? Message(place, found).Text() : Error(404, "Not Found");
            case "getMessages":
                if (Find(message.Long("chat_id")) is not { } group) return Error(400, "Chat not found");
                // На месте удалённых сообщений стоит null.
                var several = message.List("message_ids").Select(id => group.Messages.FirstOrDefault(item => item.Id == id.GetInt64())).ToList();
                return Td.Make("messages", ("total_count", several.Count), ("messages", new JsonArray([.. several.Select(item => item is null ? null : (JsonNode)Message(group, item))]))).Text();
            case "setChatMessageAutoDeleteTime":
                if (Find(message.Long("chat_id")) is not { } fading) return Error(400, "Chat not found");
                fading.AutoDelete = message.Int("message_auto_delete_time");
                cloud.Save();
                Tell(null, Td.Make("updateChatMessageAutoDeleteTime", ("chat_id", fading.ChatId), ("message_auto_delete_time", fading.AutoDelete)));
                return Ok;
            case "deleteMessages":
                if (Find(message.Long("chat_id")) is not { } home) return Error(400, "Chat not found");
                var ids = message.List("message_ids").Select(id => id.GetInt64()).ToList();
                // Удаление сообщения, которое ещё уходит, отменяет отправку. А если оно только что дошло, TDLib сама понимает, о чём речь.
                lock (arrived)
                    foreach (var id in ids.ToList())
                        if (arrived.TryGetValue(id, out var real)) ids.Add(real);
                        else if (flights.TryGetValue(id, out var leaving))
                        {
                            arrived[id] = 0;
                            leaving.Cancel();
                        }
                foreach (var id in ids) cloud.Delete(home, id);
                Tell(null, Td.Make("updateDeleteMessages", ("chat_id", home.ChatId), ("message_ids", new JsonArray([.. ids.Select(id => (JsonNode)id)])), ("is_permanent", true), ("from_cache", false)));
                return Ok;
            case "getInstalledBackgrounds":
                return Td.Make("backgrounds", ("backgrounds", new JsonArray([.. cloud.Papers.Where(paper => paper.Listed).Select(Background)]))).Text();
            case "searchBackground":
                return cloud.Papers.FirstOrDefault(paper => paper.Name == message.Str("name")) is { } paper ? Background(paper).Text() : Error(400, "WALLPAPER_INVALID");
            case "downloadFile" when message.Int("file_id") >= FirstFaceFile:
                return DownloadFace(message.Int("file_id"));
            case "downloadFile" when message.Int("file_id") >= FirstPaperFile:
                return DownloadPaper(message.Int("file_id"));
            case "downloadFile":
                return Download(message);
            case "readFilePart":
                return ReadPart(message);
            case "deleteFile":
                downloaded.TryRemove(message.Int("file_id"), out _);
                foreach (var shelf in new[] { "wallpapers", "faces" })
                    if (Path.Combine(work, shelf, message.Int("file_id").ToString()) is var copy && File.Exists(copy)) File.Delete(copy);
                return Ok;
            default:
                return Ok;
        }
    }

    private JsonObject Background(FakePaper paper)
    {
        var number = cloud.Papers.IndexOf(paper);
        var fill = paper.Colors switch
        {
            [var one] => Td.Make("backgroundFillSolid", ("color", one)),
            [var top, var bottom] => Td.Make("backgroundFillGradient", ("top_color", top), ("bottom_color", bottom), ("rotation_angle", paper.Angle)),
            var many => Td.Make("backgroundFillFreeformGradient", ("colors", new JsonArray([.. many.Select(color => (JsonNode)color)]))),
        };
        return Td.Make("background", ("id", Td.Int64(5_000_000_000_000 + number)), ("is_default", paper.Default), ("is_dark", paper.Dark), ("name", paper.Name),
            ("document", paper.Content.Length == 0 ? null : Td.Make("document", ("file_name", "pattern.tgv"), ("mime_type", paper.IsPattern ? "application/x-tgwallpattern" : "image/jpeg"),
                ("thumbnail", paper.Small.Length == 0 ? null : Td.Make("thumbnail", ("format", Td.Make("thumbnailFormatPng")), ("width", 155), ("height", 320), ("file", PaperFile(number, small: true)))),
                ("document", PaperFile(number, small: false)))),
            ("type", paper.Content.Length == 0 ? Td.Make("backgroundTypeFill", ("fill", fill))
                : paper.IsPattern ? Td.Make("backgroundTypePattern", ("fill", fill), ("intensity", paper.Intensity), ("is_inverted", paper.Inverted), ("is_moving", false))
                : Td.Make("backgroundTypeWallpaper", ("is_blurred", paper.Blurred), ("is_moving", false))));
    }

    /// <summary>Номера файлов у обоев свои, чтобы не путались с материалами.</summary>
    private JsonObject PaperFile(int number, bool small, string path = "")
    {
        var size = small ? cloud.Papers[number].Small.Length : cloud.Papers[number].Content.Length;
        return Td.Make("file", ("id", FirstPaperFile + number * 2 + (small ? 1 : 0)), ("size", size),
            ("local", Td.Make("localFile", ("path", path), ("can_be_downloaded", true), ("is_downloading_completed", path.Length > 0), ("downloaded_size", path.Length > 0 ? size : 0))));
    }

    private string DownloadPaper(int file)
    {
        var (number, small) = ((file - FirstPaperFile) / 2, file % 2 == 1);
        if (number >= cloud.Papers.Count) return Error(400, "Invalid file identifier");
        var path = Path.Combine(Directory.CreateDirectory(Path.Combine(work, "wallpapers")).FullName, file.ToString());
        File.WriteAllBytes(path, small ? cloud.Papers[number].Small : cloud.Papers[number].Content);
        return PaperFile(number, small, path).Text();
    }

    private string SignIn()
    {
        cloud.SignedIn = true;
        cloud.Save();
        SetState("authorizationStateReady");
        return Ok;
    }

    private string SendMessage(JsonElement message)
    {
        if (Find(message.Long("chat_id")) is not { } chat) return Error(400, "Chat not found");
        var content = message.Obj("input_message_content")!.Value;
        if (content.Type() != "inputMessageDocument") return Error(400, "Сейф отправляет только документы");
        var path = content.Obj("document")!.Value.Obj("document")!.Value.Str("path");
        if (!File.Exists(path)) return Error(400, "Can't get stat about the file");
        var fate = cloud.FateOf(Path.GetFileName(path));
        if (fate is Fate.Refuse { AtOnce: true } refuse) return Error(refuse.Code, refuse.Text);
        var (id, file) = (Interlocked.Increment(ref lastTemporary), Interlocked.Increment(ref lastFile));
        var flight = flights[id] = new CancellationTokenSource();
        _ = Task.Run(() => Fly(id, file, chat, path, fate, flight.Token));
        return Td.Make("message", ("id", id), ("chat_id", chat.ChatId), ("sending_state", Td.Make("messageSendingStatePending")), ("content", Document(Path.GetFileName(path), file, new FileInfo(path).Length))).Text();
    }

    private string Forward(JsonElement message)
    {
        if (Find(message.Long("chat_id")) is not { } to || Find(message.Long("from_chat_id")) is not { } from) return Error(400, "Chat not found");
        if (cloud.CopyRefusal is { } refusal) return Error(refusal.Code, refusal.Text);
        var ids = message.List("message_ids").Select(id => id.GetInt64()).ToList();
        if (ids.Count > 100 || ids.Zip(ids.Skip(1)).Any(pair => pair.First >= pair.Second)) return Error(400, "Message identifiers must be in a strictly increasing order");
        var answers = new JsonArray();
        foreach (var id in ids)
        {
            if (from.Messages.FirstOrDefault(item => item.Id == id) is not { } original)
            {
                answers.Add(null);
                continue;
            }
            var (temporary, file) = (Interlocked.Increment(ref lastTemporary), Interlocked.Increment(ref lastFile));
            answers.Add(Td.Make("message", ("id", temporary), ("chat_id", to.ChatId), ("sending_state", Td.Make("messageSendingStatePending")), ("content", Document(original.Name, file, original.Size))));
            _ = Task.Run(async () =>
            {
                await Task.Delay(5);
                if (dead) return;
                FakeMessage copy;
                try
                {
                    copy = cloud.Copy(from, original, to);
                }
                catch (IOException)
                {
                    // Пока копировали, исходное сообщение удалили.
                    Update(Td.Make("updateMessageSendFailed", ("old_message_id", temporary), ("error", Td.Make("error", ("code", 400), ("message", "MESSAGE_ID_INVALID"))),
                        ("message", Td.Make("message", ("id", temporary), ("chat_id", to.ChatId), ("sending_state", Td.Make("messageSendingStateFailed"))))));
                    return;
                }
                Tell(this, Td.Make("updateNewMessage", ("message", Message(to, copy))));
                Update(Td.Make("updateMessageSendSucceeded", ("old_message_id", temporary), ("message", Message(to, copy))));
            });
        }
        return Td.Make("messages", ("total_count", ids.Count), ("messages", answers)).Text();
    }

    /// <summary>Хозяин зашёл в обычный Telegram и удалил сообщения оттуда, мимо программы.</summary>
    public void DeleteByHand(FakeChat chat, IReadOnlyCollection<long> ids)
    {
        foreach (var id in ids) cloud.Delete(chat, id);
        Tell(null, Td.Make("updateDeleteMessages", ("chat_id", chat.ChatId), ("message_ids", new JsonArray([.. ids.Select(id => (JsonNode)id)])), ("is_permanent", true), ("from_cache", false)));
    }

    /// <summary>Удалил группу целиком. Библиотека ещё помнит, что такая была, но пользователь в ней больше не состоит.</summary>
    public void DeleteByHand(FakeChat chat)
    {
        lock (cloud.Gate)
        {
            chat.Status = "chatMemberStatusBanned";
            cloud.Save();
        }
        Tell(null, Td.Make("updateSupergroup", ("supergroup", Supergroup(chat))));
    }

    private async Task Fly(long id, int file, FakeChat chat, string path, Fate fate, CancellationToken stop)
    {
        try
        {
            var size = new FileInfo(path).Length;
            var done = Math.Min(cloud.Parts.GetValueOrDefault(path), size);
            Progress();
            while (done < size)
            {
                var step = cloud.BytesPerSecond == long.MaxValue ? size : Math.Max(1, cloud.BytesPerSecond / 5);
                if (cloud.BytesPerSecond != long.MaxValue) await Task.Delay(200, stop);
                if (!cloud.Online)
                {
                    await Task.Delay(20, stop);
                    continue;
                }
                if (fate is Fate.StopAt { Bytes: var limit } && done >= limit) await Task.Delay(Timeout.Infinite, stop);
                done = Math.Min(size, done + step);
                if (fate is Fate.StopAt { Bytes: var edge }) done = Math.Min(done, edge);
                cloud.Parts[path] = done;
                Progress();
            }
            await Task.Yield();
            stop.ThrowIfCancellationRequested();
            if (fate is Fate.Refuse refuse)
            {
                Update(Td.Make("updateMessageSendFailed", ("old_message_id", id), ("error", Td.Make("error", ("code", refuse.Code), ("message", refuse.Text))),
                    ("message", Td.Make("message", ("id", id), ("chat_id", chat.ChatId), ("sending_state", Td.Make("messageSendingStateFailed", ("retry_after", refuse.RetryAfter)))))));
                return;
            }
            FakeMessage message;
            lock (arrived)
            {
                if (!arrived.TryAdd(id, 0)) return;
                message = cloud.Accept(chat, path, (fate as Fate.Cut)?.Bytes ?? 0);
                arrived[id] = message.Id;
            }
            // Остальные устройства узнают о новом сообщении сразу.
            Tell(this, Td.Make("updateNewMessage", ("message", Message(chat, message))));
            if (fate is Fate.LoseAnswer) await Task.Delay(Timeout.Infinite, stop);
            Update(Td.Make("updateMessageSendSucceeded", ("old_message_id", id), ("message", Message(chat, message))));

            void Progress() => Update(Td.Make("updateFile", ("file", Td.Make("file", ("id", file), ("size", size), ("remote", Td.Make("remoteFile", ("uploaded_size", done), ("is_uploading_completed", done == size)))))));
        }
        catch (Exception e) when (e is OperationCanceledException or IOException)
        {
        }
        finally
        {
            flights.TryRemove(id, out _);
        }
    }

    /// <summary>Рассылает событие всем устройствам, кроме того, что его вызвало.</summary>
    private void Tell(FakeTdlib? except, JsonObject update)
    {
        List<FakeTdlib> devices;
        lock (cloud.Gate) devices = [.. cloud.Devices];
        foreach (var device in devices.Where(device => device != except)) device.Update((JsonObject)device.Own(update).DeepClone());
    }

    /// <summary>Номера файлов у каждого устройства свои, поэтому сообщение пересобирается для него заново.</summary>
    private JsonObject Own(JsonObject update)
    {
        if ((string?)update["@type"] != "updateNewMessage") return update;
        var message = update["message"]!;
        var chat = Known().First(chat => chat.ChatId == (long)message["chat_id"]!);
        return Td.Make("updateNewMessage", ("message", Message(chat, chat.Messages.First(item => item.Id == (long)message["id"]!))));
    }

    private string Search(JsonElement message)
    {
        if (Find(message.Long("chat_id")) is not { } chat) return Error(400, "Chat not found");
        var (from, limit) = (message.Long("from_message_id"), message.Int("limit"));
        List<FakeMessage> page;
        lock (cloud.Gate) page = [.. chat.Messages.Where(item => from == 0 || item.Id < from).OrderByDescending(item => item.Id).Take(limit)];
        return Td.Make("foundChatMessages", ("total_count", chat.Messages.Count), ("messages", new JsonArray([.. page.Select(item => Message(chat, item))])),
            ("next_from_message_id", page.Count < limit ? 0 : page[^1].Id)).Text();
    }

    /// <summary>Файл качается одним потоком: новый запрос обрывает прежний.</summary>
    private string DownloadLater(JsonElement message)
    {
        var id = message.Int("file_id");
        var own = new CancellationTokenSource();
        if (downloads.TryGetValue(id, out var before)) before.Cancel();
        downloads[id] = own;
        _ = Task.Run(async () =>
        {
            await Task.Delay(cloud.DownloadTime, own.Token).ConfigureAwait(ConfigureAwaitOptions.SuppressThrowing);
            Reply(message, own.IsCancellationRequested ? Error(200, "Canceled by another downloadFile request") : Download(message));
        });
        return "";
    }

    private string Download(JsonElement message)
    {
        var id = message.Int("file_id");
        if (!files.TryGetValue(id, out var file)) return Error(400, "Invalid file identifier");
        lock (cloud.Gate)
            if (!File.Exists(cloud.PathOf(file.Chat, file.Message.Id))) return Error(400, "FILE_REFERENCE_EXPIRED");
        var limit = message.Long("limit");
        Fetched += limit == 0 ? file.Message.Size : Math.Min(limit, file.Message.Size - message.Long("offset"));
        downloaded[id] = true;
        return Td.Make("file", ("id", id), ("size", file.Message.Size), ("local", Td.Make("localFile", ("path", ""), ("is_downloading_completed", limit == 0)))).Text();
    }

    private string ReadPart(JsonElement message)
    {
        var id = message.Int("file_id");
        if (!files.TryGetValue(id, out var file) || !downloaded.ContainsKey(id)) return Error(400, "File is not downloaded");
        using var stream = File.OpenRead(cloud.PathOf(file.Chat, file.Message.Id));
        stream.Position = message.Long("offset");
        var data = new byte[Math.Min(message.Long("count"), stream.Length - stream.Position)];
        stream.ReadExactly(data);
        return Td.Make("data", ("data", Convert.ToBase64String(data))).Text();
    }

    private List<FakeChat> Known()
    {
        lock (cloud.Gate) return [.. cloud.Chats];
    }

    /// <summary>В удалённой группе ничего ни прочитать, ни отправить.</summary>
    private FakeChat? Find(long chatId) => met.ContainsKey(chatId) ? Known().FirstOrDefault(chat => chat.ChatId == chatId && chat.Status != "chatMemberStatusBanned") : null;

    private void Announce(FakeChat chat)
    {
        met[chat.ChatId] = true;
        Update(Td.Make("updateSupergroup", ("supergroup", Supergroup(chat))));
        Update(Td.Make("updateNewChat", ("chat", Chat(chat))));
    }

    private static JsonObject Chat(FakeChat chat) => Td.Make("chat", ("id", chat.ChatId), ("title", chat.Title), ("permissions", Td.Make("chatPermissions", ("can_send_documents", true))), ("message_auto_delete_time", chat.AutoDelete),
        ("type", Td.Make("chatTypeSupergroup", ("supergroup_id", chat.Number), ("is_channel", chat.Channel))), ("photo", Face(chat)));

    /// <summary>Логотип группы, каким его описывает TDLib.</summary>
    private static JsonObject? Face(FakeChat chat, string path = "") => chat.Photo is not { } photo ? null : Td.Make("chatPhotoInfo", ("small", FaceFile(chat, photo, path)), ("big", FaceFile(chat, photo, path)));

    private static JsonObject FaceFile(FakeChat chat, byte[] photo, string path) => Td.Make("file", ("id", FirstFaceFile + (int)(chat.Number % 1_000_000)), ("size", photo.Length),
        ("local", Td.Make("localFile", ("path", path), ("can_be_downloaded", true), ("is_downloading_completed", path.Length > 0), ("downloaded_size", path.Length > 0 ? photo.Length : 0))),
        ("remote", Td.Make("remoteFile", ("unique_id", Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(photo))[..16]))));

    private string DownloadFace(int file)
    {
        var chat = Known().First(chat => FirstFaceFile + (int)(chat.Number % 1_000_000) == file);
        var path = Path.Combine(Directory.CreateDirectory(Path.Combine(work, "faces")).FullName, file.ToString());
        File.WriteAllBytes(path, chat.Photo!);
        return FaceFile(chat, chat.Photo!, path).Text();
    }

    /// <summary>Хозяин группы сменил логотип в самом Telegram.</summary>
    public void SetPhoto(FakeChat chat, byte[]? photo)
    {
        chat.Photo = photo;
        cloud.Save();
        Tell(null, Td.Make("updateChatPhoto", ("chat_id", chat.ChatId), ("photo", Face(chat))));
    }

    private static JsonObject Supergroup(FakeChat chat) => Td.Make("supergroup", ("id", chat.Number), ("status", Td.Make(chat.Status)), ("member_count", chat.Members), ("is_channel", chat.Channel),
        ("usernames", chat.Address.Length == 0 ? null : Td.Make("usernames", ("active_usernames", new JsonArray(chat.Address)))));

    private JsonObject Message(FakeChat chat, FakeMessage message)
    {
        var known = files.FirstOrDefault(file => file.Value.Message.Id == message.Id && file.Value.Chat == chat).Key;
        if (known == 0) files[known = Interlocked.Increment(ref lastFile)] = (chat, message);
        return Td.Make("message", ("id", message.Id), ("chat_id", chat.ChatId), ("is_outgoing", message.Mine), ("date", message.Date), ("content", Document(message.Name, known, message.Size)));
    }

    private static JsonObject Document(string name, int file, long size) => Td.Make("messageDocument", ("document", Td.Make("document", ("file_name", name), ("mime_type", "application/octet-stream"),
        ("document", Td.Make("file", ("id", file), ("size", size))))));

    private static string Error(int code, string text) => Td.Make("error", ("code", code), ("message", text)).Text();

    public void Update(JsonObject update)
    {
        Verify(() => check?.Update(JsonDocument.Parse(update.Text()).RootElement));
        if (dead) return;
        update["@client_id"] = client;
        inbox.Add(update.Text());
    }

    private void Verify(Action action)
    {
        try
        {
            action();
        }
        catch (Exception e)
        {
            Mismatch ??= e;
        }
    }
}
