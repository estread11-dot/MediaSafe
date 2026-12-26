using System.Collections.Concurrent;
using System.Text.Json;

namespace MediaSafe.Telegram;

/// <summary>Группа или канал, где может лежать архив.</summary>
public sealed record ChatInfo
{
    public required long Id { get; init; }
    public required string Title { get; init; }
    public bool IsChannel { get; init; }

    /// <summary>Создал сам пользователь.</summary>
    public bool Mine { get; init; }

    public int Members { get; init; }

    /// <summary>Найти и прочитать может кто угодно. Для архива такая группа не годится.</summary>
    public bool IsOpen { get; init; }

    /// <summary>Пользователю разрешено отправлять туда файлы.</summary>
    public bool CanSend { get; init; }

    /// <summary>Пользователю разрешено удалять свои файлы.</summary>
    public bool CanDelete { get; init; }

    /// <summary>Через сколько секунд Telegram сам стирает сообщения в этой группе. Ноль — не стирает.</summary>
    public int AutoDelete { get; init; }

    /// <summary>Крошечная картинка группы в base64, если она есть.</summary>
    public string Photo { get; init; } = "";

    /// <summary>Файл с логотипом и метка, которая меняется вместе с ним. Пустая, если логотипа нет.</summary>
    public int PhotoFile { get; init; }

    public string PhotoKey { get; init; } = "";
}

/// <summary>
/// Группы и каналы аккаунта. Список читается, только когда пользователь сам открыл выбор. Дальше программа
/// работает лишь с теми, которые он отметил, а остальные чаты не читает.
/// </summary>
public sealed class Chats
{
    private const long SupergroupBase = -1_000_000_000_000;
    private const int MaxPages = 20;
    private const string SpareMark = ", запасная";

    /// <summary>Длиннее названий групп Telegram не принимает.</summary>
    private const int LongestTitle = 128;

    private readonly TdClient td;
    private readonly ConcurrentDictionary<long, JsonElement> chats = new();
    private readonly ConcurrentDictionary<long, JsonElement> supergroups = new();
    private readonly ConcurrentDictionary<long, int> autoDelete = new();

    public Chats(TdClient td)
    {
        this.td = td;
        td.On("updateNewChat", update =>
        {
            if (update.Obj("chat") is { } chat) Learn(chat);
        });
        td.On("updateChatMessageAutoDeleteTime", update =>
        {
            autoDelete[update.Long("chat_id")] = update.Int("message_auto_delete_time");
            AutoDeleteChanged?.Invoke(update.Long("chat_id"), update.Int("message_auto_delete_time"));
        });
        td.On("updateChatTitle", update => LookChanged?.Invoke(update.Long("chat_id")));
        td.On("updateChatPhoto", update => LookChanged?.Invoke(update.Long("chat_id")));
        td.On("updateSupergroup", update =>
        {
            if (update.Obj("supergroup") is not { } group) return;
            var id = group.Long("id");
            var isOther = !supergroups.TryGetValue(id, out var known) || known.Obj("status")?.Type() != group.Obj("status")?.Type();
            supergroups[id] = group;
            // Группу удалили, или у пользователя в ней другие права.
            if (isOther) LookChanged?.Invoke(SupergroupBase - id);
        });
    }

    /// <summary>В группе включили или выключили автоудаление сообщений.</summary>
    public event Action<long, int>? AutoDeleteChanged;

    /// <summary>Группу переименовали, сменили ей логотип или удалили.</summary>
    public event Action<long>? LookChanged;

    private JsonElement Learn(JsonElement chat)
    {
        autoDelete[chat.Long("id")] = chat.Int("message_auto_delete_time");
        return chats[chat.Long("id")] = chat;
    }

    /// <summary>Закрытые группы и каналы, куда можно складывать файлы. Свои первыми.</summary>
    public async Task<IReadOnlyList<ChatInfo>> List()
    {
        await LoadChats().ConfigureAwait(false);
        var all = chats.Values.Select(Describe).OfType<ChatInfo>().Where(chat => chat is { IsOpen: false, CanSend: true }).ToList();
        // Запасная группа стоит рядом со своей основной. Выбирать её незачем: в ней только копии.
        var spares = all.Select(chat => SpareTitle(chat.Title)).ToHashSet();
        return [.. all.Where(chat => !spares.Contains(chat.Title))
            .OrderByDescending(chat => chat.Mine).ThenBy(chat => chat.Title, StringComparer.CurrentCultureIgnoreCase)];
    }

    /// <summary>
    /// Есть ли такая группа у аккаунта. После запуска библиотека не знает ни одного чата, пока не загрузит
    /// их список, и на любой вопрос отвечает «чата нет». Поэтому сначала надо познакомиться.
    /// </summary>
    public async Task<bool> Know(long chatId) => await Chat(chatId).ConfigureAwait(false) is not null;

    /// <summary>Свежие сведения о группе. Null — её больше нет или пользователь из неё вышел.</summary>
    public async Task<ChatInfo?> Find(long chatId)
    {
        if (await Chat(chatId).ConfigureAwait(false) is not { } chat || chat.Obj("type") is not { } type || type.Type() != "chatTypeSupergroup") return null;
        var id = type.Long("supergroup_id");
        supergroups[id] = await td.Call("getSupergroup", ("supergroup_id", id)).ConfigureAwait(false);
        return Describe(chat);
    }

    /// <summary>Создаёт закрытую группу или канал, где есть только сам пользователь.</summary>
    public async Task<ChatInfo> Create(string title, bool channel)
    {
        var created = await td.Call("createNewSupergroupChat", ("title", title), ("is_forum", false), ("is_channel", channel), ("message_auto_delete_time", 0)).ConfigureAwait(false);
        var chat = await Find(created.Long("id")).ConfigureAwait(false) ?? throw new TdError(404, "Chat not found");
        if (chat.AutoDelete == 0) return chat;
        // В настройках Telegram автоудаление можно включить сразу для всех новых групп. Архиву оно ни к чему.
        await td.Call("setChatMessageAutoDeleteTime", ("chat_id", chat.Id), ("message_auto_delete_time", 0)).ConfigureAwait(false);
        return chat with { AutoDelete = 0 };
    }

    /// <summary>Создаёт запасную группу и убирает её с глаз: в архив чатов и без уведомлений.</summary>
    /// <param name="title">Название основной группы.</param>
    public async Task<ChatInfo> CreateReserve(string title)
    {
        var chat = await Create(SpareTitle(title), channel: false).ConfigureAwait(false);
        await Quietly("setChatNotificationSettings", ("chat_id", chat.Id), ("notification_settings", Td.Make("chatNotificationSettings", ("mute_for", int.MaxValue)))).ConfigureAwait(false);
        await Quietly("addChatToList", ("chat_id", chat.Id), ("chat_list", Td.Make("chatListArchive"))).ConfigureAwait(false);
        return chat;
    }

    private static string SpareTitle(string title) => (title.Length > LongestTitle - SpareMark.Length ? title[..(LongestTitle - SpareMark.Length)] : title) + SpareMark;

    /// <summary>Запасная группа становится основной: получает её название и возвращается в общий список.</summary>
    public async Task Promote(long chatId, string title)
    {
        await Quietly("setChatTitle", ("chat_id", chatId), ("title", title)).ConfigureAwait(false);
        await Quietly("addChatToList", ("chat_id", chatId), ("chat_list", Td.Make("chatListMain"))).ConfigureAwait(false);
        await Quietly("setChatNotificationSettings", ("chat_id", chatId), ("notification_settings", Td.Make("chatNotificationSettings", ("use_default_mute_for", true)))).ConfigureAwait(false);
    }

    /// <summary>Мелочь для порядка: если не выйдет, архиву это не помешает.</summary>
    private async Task Quietly(string function, params (string, System.Text.Json.Nodes.JsonNode?)[] fields)
    {
        try
        {
            await td.Call(function, fields).ConfigureAwait(false);
        }
        catch (TdError e)
        {
            Storage.ErrorLog.Write("Вид группы", e);
        }
    }

    private async Task<JsonElement?> Chat(long chatId)
    {
        if (await Ask().ConfigureAwait(false) is { } known) return known;
        await LoadChats().ConfigureAwait(false);
        return await Ask().ConfigureAwait(false);

        async Task<JsonElement?> Ask()
        {
            try
            {
                return Learn(await td.Call("getChat", ("chat_id", chatId)).ConfigureAwait(false));
            }
            catch (TdError e) when (e.Code is 400 or 404)
            {
                return null;
            }
        }
    }

    private async Task LoadChats()
    {
        // Группа могла лежать и в архиве чатов.
        foreach (var list in new[] { "chatListMain", "chatListArchive" })
        {
            try
            {
                for (var page = 0; page < MaxPages; page++)
                    await td.Call("loadChats", ("chat_list", Td.Make(list)), ("limit", 100)).ConfigureAwait(false);
            }
            catch (TdError e) when (e.Code == 404)
            {
                // Так TDLib сообщает, что чаты в этом списке кончились.
            }
        }
    }

    /// <summary>Маленькие старые группы не годятся: в них у каждого участника своя нумерация сообщений.</summary>
    private ChatInfo? Describe(JsonElement chat)
    {
        if (chat.Obj("type") is not { } type || type.Type() != "chatTypeSupergroup") return null;
        if (!supergroups.TryGetValue(type.Long("supergroup_id"), out var info) || info.Obj("status") is not { } status) return null;
        // Удалённую группу библиотека ещё помнит, но пользователь в ней уже не состоит.
        if (info.Bool("is_direct_messages_group") || status.Type() is "chatMemberStatusLeft" or "chatMemberStatusBanned") return null;
        var channel = info.Bool("is_channel");
        var rights = status.Obj("rights");
        var forAll = chat.Obj("permissions") ?? default;
        var (send, delete) = status.Type() switch
        {
            "chatMemberStatusCreator" => (true, true),
            "chatMemberStatusAdministrator" when channel => (rights?.Bool("can_post_messages") == true, true),
            "chatMemberStatusAdministrator" => (true, true),
            "chatMemberStatusMember" when !channel => (forAll.Bool("can_send_documents"), true),
            "chatMemberStatusRestricted" when !channel && status.Bool("is_member") => (forAll.Bool("can_send_documents") && status.Obj("permissions")?.Bool("can_send_documents") == true, true),
            _ => (false, false),
        };
        return new ChatInfo
        {
            Id = chat.Long("id"), Title = chat.Str("title"), IsChannel = channel, Members = info.Int("member_count"),
            Mine = status.Type() == "chatMemberStatusCreator", CanSend = send, CanDelete = delete,
            IsOpen = info.Obj("usernames")?.List("active_usernames").Any() == true || info.Bool("has_location"),
            Photo = chat.Obj("photo")?.Obj("minithumbnail")?.Str("data") ?? "", AutoDelete = autoDelete.GetValueOrDefault(chat.Long("id")),
            PhotoFile = chat.Obj("photo")?.Obj("small")?.Int("id") ?? 0, PhotoKey = chat.Obj("photo")?.Obj("small")?.Obj("remote")?.Str("unique_id") ?? "",
        };
    }

    public static bool IsSuitable(long chatId) => chatId < SupergroupBase;
}
