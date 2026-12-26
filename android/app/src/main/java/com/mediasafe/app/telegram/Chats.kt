package com.mediasafe.app.telegram

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** Группа или канал, где может лежать архив. */
data class ChatInfo(
    val id: Long,
    val title: String,
    val isChannel: Boolean,

    /** Создал сам пользователь. */
    val mine: Boolean,
    val members: Int,

    /** Найти и прочитать может кто угодно. Для архива такая группа не годится. */
    val isOpen: Boolean,

    /** Пользователю разрешено отправлять туда файлы. */
    val canSend: Boolean,

    /** Через сколько секунд Telegram сам стирает сообщения в этой группе. Ноль — не стирает. */
    val autoDelete: Int = 0,
)

/**
 * Группы и каналы аккаунта. Список читается, только когда пользователь сам открыл выбор. Дальше приложение
 * работает лишь с теми, которые он отметил, а остальные чаты не читает.
 */
class Chats(private val td: TdClient) {
    private val chats = ConcurrentHashMap<Long, JsonObject>()
    private val supergroups = ConcurrentHashMap<Long, JsonObject>()
    private val autoDelete = ConcurrentHashMap<Long, Int>()
    private val fading = CopyOnWriteArrayList<(Long, Int) -> Unit>()

    init {
        td.on("updateNewChat") { update -> update.obj("chat")?.let(::learn) }
        td.on("updateChatMessageAutoDeleteTime") { update ->
            val seconds = update.long("message_auto_delete_time").toInt()
            autoDelete[update.long("chat_id")] = seconds
            fading.forEach { it(update.long("chat_id"), seconds) }
        }
        td.on("updateSupergroup") { update -> update.obj("supergroup")?.let { supergroups[it.long("id")] = it } }
    }

    /** В группе включили или выключили автоудаление сообщений. */
    fun onAutoDelete(listener: (Long, Int) -> Unit) {
        fading += listener
    }

    private fun learn(chat: JsonObject): JsonObject {
        autoDelete[chat.long("id")] = chat.long("message_auto_delete_time").toInt()
        chats[chat.long("id")] = chat
        return chat
    }

    /** Закрытые группы и каналы, куда можно складывать файлы. Свои первыми. */
    suspend fun list(): List<ChatInfo> {
        loadChats()
        return chats.values.mapNotNull(::describe).filter { !it.isOpen && it.canSend }.sortedWith(compareByDescending<ChatInfo> { it.mine }.thenBy { it.title.lowercase() })
    }

    /**
     * Есть ли такая группа у аккаунта. После запуска библиотека не знает ни одного чата, пока не загрузит
     * их список, и на любой вопрос отвечает «чата нет». Поэтому сначала надо познакомиться.
     */
    suspend fun know(chatId: Long): Boolean = chat(chatId) != null

    /** Свежие сведения о группе. Null — её больше нет или пользователь из неё вышел. */
    suspend fun find(chatId: Long): ChatInfo? {
        val chat = chat(chatId) ?: return null
        val type = chat.obj("type")?.takeIf { it.type == "chatTypeSupergroup" } ?: return null
        val id = type.long("supergroup_id")
        supergroups[id] = td.call("getSupergroup") { put("supergroup_id", id) }
        return describe(chat)
    }

    /** Создаёт закрытую группу или канал, где есть только сам пользователь. */
    suspend fun create(title: String, channel: Boolean): ChatInfo {
        val created = td.call("createNewSupergroupChat") {
            put("title", title)
            put("is_forum", false)
            put("is_channel", channel)
            put("message_auto_delete_time", 0)
        }
        val chat = find(created.long("id")) ?: throw TdError(404, "Chat not found")
        if (chat.autoDelete == 0) return chat
        // В настройках Telegram автоудаление можно включить сразу для всех новых групп. Архиву оно ни к чему.
        td.call("setChatMessageAutoDeleteTime") {
            put("chat_id", chat.id)
            put("message_auto_delete_time", 0)
        }
        return chat.copy(autoDelete = 0)
    }

    private suspend fun chat(chatId: Long): JsonObject? {
        ask(chatId)?.let { return it }
        loadChats()
        return ask(chatId)
    }

    private suspend fun ask(chatId: Long): JsonObject? = try {
        learn(td.call("getChat") { put("chat_id", chatId) })
    } catch (e: TdError) {
        if (e.code == 400 || e.code == 404) null else throw e
    }

    private suspend fun loadChats() {
        // Группа могла лежать и в архиве чатов.
        for (list in listOf("chatListMain", "chatListArchive")) try {
            repeat(PAGES) {
                td.call("loadChats") {
                    putTyped("chat_list", list)
                    put("limit", 100)
                }
            }
        } catch (e: TdError) {
            // Так TDLib сообщает, что чаты в этом списке кончились.
            if (e.code != 404) throw e
        }
    }

    /** Маленькие старые группы не годятся: в них у каждого участника своя нумерация сообщений. */
    private fun describe(chat: JsonObject): ChatInfo? {
        val type = chat.obj("type")?.takeIf { it.type == "chatTypeSupergroup" } ?: return null
        val info = supergroups[type.long("supergroup_id")] ?: return null
        val status = info.obj("status") ?: return null
        if (info.bool("is_direct_messages_group")) return null
        val channel = info.bool("is_channel")
        val forAll = chat.obj("permissions")?.bool("can_send_documents") ?: false
        val send = when (status.type) {
            "chatMemberStatusCreator" -> true
            "chatMemberStatusAdministrator" -> !channel || status.obj("rights")?.bool("can_post_messages") == true
            "chatMemberStatusMember" -> !channel && forAll
            "chatMemberStatusRestricted" -> !channel && forAll && status.bool("is_member") && status.obj("permissions")?.bool("can_send_documents") == true
            else -> false
        }
        return ChatInfo(
            id = chat.long("id"), title = chat.string("title"), isChannel = channel, mine = status.type == "chatMemberStatusCreator",
            members = info.long("member_count").toInt(), canSend = send,
            isOpen = (info.obj("usernames")?.get("active_usernames") as? JsonArray).orEmpty().isNotEmpty() || info.bool("has_location"),
            autoDelete = autoDelete[chat.long("id")] ?: 0,
        )
    }

    private companion object {
        const val PAGES = 20
    }
}
