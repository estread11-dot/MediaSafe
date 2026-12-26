package com.mediasafe.app.telegram

import kotlinx.serialization.json.JsonArray
import com.mediasafe.app.storage.ErrorLog
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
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

    /** Файл с логотипом и метка, которая меняется вместе с ним. Пустая, если логотипа нет. */
    val photoFile: Long = 0,
    val photoKey: String = "",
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
    private val looks = CopyOnWriteArrayList<(Long) -> Unit>()

    init {
        td.on("updateNewChat") { update -> update.obj("chat")?.let(::learn) }
        td.on("updateChatMessageAutoDeleteTime") { update ->
            val seconds = update.long("message_auto_delete_time").toInt()
            autoDelete[update.long("chat_id")] = seconds
            fading.forEach { it(update.long("chat_id"), seconds) }
        }
        td.on("updateChatTitle") { update -> looks.forEach { it(update.long("chat_id")) } }
        td.on("updateChatPhoto") { update -> looks.forEach { it(update.long("chat_id")) } }
        td.on("updateSupergroup") { update ->
            val group = update.obj("supergroup") ?: return@on
            val id = group.long("id")
            val before = supergroups.put(id, group)
            // Группу удалили, или у пользователя в ней другие права.
            if (before?.obj("status")?.type != group.obj("status")?.type) looks.forEach { it(SUPERGROUPS - id) }
        }
    }

    /** Группу переименовали, сменили ей логотип или удалили. */
    fun onLook(listener: (Long) -> Unit) {
        looks += listener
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
        val all = chats.values.mapNotNull(::describe).filter { !it.isOpen && it.canSend }
        // Запасная группа стоит рядом со своей основной. Выбирать её незачем: в ней только копии.
        val titles = all.map { it.title }.toSet()
        return all.filter { !it.title.endsWith(SPARE_MARK) || titles.none { title -> spareTitle(title) == it.title } }.sortedWith(compareByDescending<ChatInfo> { it.mine }.thenBy { it.title.lowercase() })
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

    /** Создаёт запасную группу и убирает её с глаз: в архив чатов и без уведомлений. [title] — название основной. */
    suspend fun createReserve(title: String): ChatInfo {
        val chat = create(spareTitle(title), channel = false)
        quietly("setChatNotificationSettings") {
            put("chat_id", chat.id)
            putTyped("notification_settings", "chatNotificationSettings") { put("mute_for", Int.MAX_VALUE) }
        }
        quietly("addChatToList") {
            put("chat_id", chat.id)
            putTyped("chat_list", "chatListArchive")
        }
        return chat
    }

    /** Запасная группа становится основной: получает её название и возвращается в общий список. */
    suspend fun promote(chatId: Long, title: String) {
        quietly("setChatTitle") {
            put("chat_id", chatId)
            put("title", title)
        }
        quietly("addChatToList") {
            put("chat_id", chatId)
            putTyped("chat_list", "chatListMain")
        }
        quietly("setChatNotificationSettings") {
            put("chat_id", chatId)
            putTyped("notification_settings", "chatNotificationSettings") { put("use_default_mute_for", true) }
        }
    }

    /** Мелочь для порядка: если не выйдет, архиву это не помешает. */
    private suspend fun quietly(function: String, fields: JsonObjectBuilder.() -> Unit) {
        try {
            td.call(function, fields)
        } catch (e: TdError) {
            ErrorLog.write("Вид группы", e)
        }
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
        // Удалённую группу библиотека ещё помнит, но пользователь в ней уже не состоит.
        if (info.bool("is_direct_messages_group") || status.type == "chatMemberStatusLeft" || status.type == "chatMemberStatusBanned") return null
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
            photoFile = chat.obj("photo")?.obj("small")?.long("id") ?: 0,
            photoKey = chat.obj("photo")?.obj("small")?.obj("remote")?.string("unique_id").orEmpty(),
        )
    }

    private companion object {
        const val PAGES = 20

        /** Длиннее названий групп Telegram не принимает. */
        const val LONGEST_TITLE = 128
        const val SPARE_MARK = ", запасная"
        fun spareTitle(title: String) = title.take(LONGEST_TITLE - SPARE_MARK.length) + SPARE_MARK

        /** Номер чата супергруппы получается из её собственного номера вычитанием из этого числа. */
        const val SUPERGROUPS = -1_000_000_000_000L
    }
}
