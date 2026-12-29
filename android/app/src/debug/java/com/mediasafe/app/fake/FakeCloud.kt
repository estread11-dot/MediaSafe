package com.mediasafe.app.fake

import com.mediasafe.app.telegram.TdTransport
import com.mediasafe.app.telegram.bool
import com.mediasafe.app.telegram.long
import com.mediasafe.app.telegram.obj
import com.mediasafe.app.telegram.string
import com.mediasafe.app.telegram.type
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

@Serializable
data class FakeMessage(val id: Long, val name: String, val size: Long, val date: Long, val mine: Boolean = true)

@Serializable
class FakeChat(
    val number: Long,
    var title: String,
    val channel: Boolean = false,
    var status: String = "chatMemberStatusCreator",
    var address: String = "",
    var archived: Boolean = false,
    var members: Int = 1,

    /** Через сколько секунд сообщения стираются сами. Ноль — никогда. */
    var autoDelete: Int = 0,

    /** Логотип группы, JPEG в base64. */
    var photo: String? = null,

    /** Номер последнего сообщения. В каждой группе они считаются отдельно. */
    var last: Long = 1000,
    val messages: MutableList<FakeMessage> = CopyOnWriteArrayList(),
) {
    @Transient
    val chatId: Long = -1_000_000_000_000 - number
}

/** Обои на поддельном сервере. [listed] ложь, если в общем списке их нет, а найти можно только по имени. */
class FakePaper(
    val name: String, val content: ByteArray = ByteArray(0), val small: ByteArray = ByteArray(0), val isPattern: Boolean = false, val listed: Boolean = true, val dark: Boolean = false,
    val inverted: Boolean = false, val blurred: Boolean = false, val colors: List<Int> = emptyList(), val angle: Int = 0, val intensity: Int = 50,
)

/** Что случится с очередной отправкой. */
sealed interface Fate {
    data object Arrive : Fate
    class Refuse(val code: Int, val text: String, val retryAfter: Double = 0.0, val atOnce: Boolean = false) : Fate

    /** Файл дойдёт, но ответ об этом потеряется. */
    data object LoseAnswer : Fate

    /** Загрузка остановится на этом байте. */
    class StopAt(val bytes: Long) : Fate

    /** Сервер сохранит только начало файла. */
    class Cut(val bytes: Int) : Fate
}

/**
 * Поддельный сервер Telegram. Всё, что на нём лежит, хранится в папке, и формат этой папки такой же, как у
 * учебной программы для Windows: её можно перенести с компьютера на телефон и обратно.
 */
class FakeCloud(private val folder: File, val now: () -> Instant = Instant::now) {
    @Serializable
    private class State(val signedIn: Boolean, val chats: List<FakeChat>)

    val chats = CopyOnWriteArrayList<FakeChat>()

    @Volatile
    var signedIn = false

    @Volatile
    var online = true
    var cloudPassword: String? = null
    var name = "Иван Петров"

    @Volatile
    var bytesPerSecond = Long.MAX_VALUE

    @Volatile
    var fateOf: (String) -> Fate = { Fate.Arrive }

    /** Автоудаление, которое пользователь включил сразу для всех новых групп. */
    var autoDeleteForNew = 0

    @Volatile
    var papers: List<FakePaper> = emptyList()

    /** Чем Telegram отвечает на просьбу скопировать сообщения. Null — копирует. */
    @Volatile
    var copyRefusal: Pair<Int, String>? = null

    /** Сколько идёт скачивание куска. */
    @Volatile
    var downloadMillis = 0L

    /** Сколько байт каждого файла уже на сервере. Повторная отправка продолжает с этого места. */
    val parts = ConcurrentHashMap<String, Long>()

    /** Все подключённые приложения: каждое узнаёт о том, что сделали другие. */
    val devices = CopyOnWriteArrayList<FakeTdlib>()

    init {
        File(folder, "files").mkdirs()
        val state = File(folder, "server.json")
        if (state.exists()) Json { ignoreUnknownKeys = true }.decodeFromString<State>(state.readText().removePrefix("\uFEFF")).let {
            signedIn = it.signedIn
            chats += it.chats
        }
    }

    @Synchronized
    fun addChat(title: String, channel: Boolean = false): FakeChat = FakeChat(1_000_000L + chats.size + 1, title, channel, autoDelete = autoDeleteForNew).also {
        chats += it
        save()
    }

    @Synchronized
    fun accept(chat: FakeChat, file: File, cut: Int = 0): FakeMessage {
        val id = ++chat.last shl 20
        val target = fileOf(chat, id)
        file.copyTo(target, overwrite = true)
        if (cut > 0) RandomAccessFile(target, "rw").use { it.setLength(minOf(cut.toLong(), it.length())) }
        parts.remove(file.path)
        return FakeMessage(id, file.name, target.length(), now().epochSecond).also {
            chat.messages += it
            save()
        }
    }

    /** Копия сообщения в другой группе. Null, если исходное уже удалили. */
    @Synchronized
    fun copy(from: FakeChat, message: FakeMessage, to: FakeChat): FakeMessage? {
        val source = fileOf(from, message.id)
        if (from.messages.none { it.id == message.id } || !source.exists()) return null
        val id = ++to.last shl 20
        source.copyTo(fileOf(to, id), overwrite = true)
        return FakeMessage(id, message.name, message.size, now().epochSecond).also {
            to.messages += it
            save()
        }
    }

    @Synchronized
    fun delete(chat: FakeChat, id: Long) {
        if (!chat.messages.removeIf { it.id == id }) return
        fileOf(chat, id).delete()
        save()
    }

    fun fileOf(chat: FakeChat, id: Long) = File(folder, "files/${chat.number}-${id shr 20}")

    @Synchronized
    fun save() = File(folder, "server.json").writeText(Json { encodeDefaults = true }.encodeToString(State(signedIn, chats)))
}

/** Сверка с официальным описанием TDLib. В учебном режиме приложения не нужна. */
interface SchemeCheck {
    fun request(request: JsonObject)
    fun update(update: JsonObject)
    fun answer(function: String, answer: JsonObject)
}

/** Поддельная TDLib, подключённая к поддельному серверу. На каждый запуск приложения своя. */
class FakeTdlib(private val cloud: FakeCloud, private val check: SchemeCheck? = null) : TdTransport {
    private val inbox = LinkedBlockingQueue<String>()
    private val met = ConcurrentHashMap.newKeySet<Long>()
    private val files = ConcurrentHashMap<Long, Pair<FakeChat, FakeMessage>>()
    private val downloaded = ConcurrentHashMap.newKeySet<Long>()
    private val postponed = ConcurrentLinkedQueue<String>()
    private val asked = ConcurrentLinkedQueue<JsonObject>()
    private val lastTemporary = AtomicLong()
    private val lastFile = AtomicLong()
    private val session = AtomicLong()
    private val downloads = ConcurrentHashMap<Long, Long>()

    /** Под какими номерами сервер принял сообщения. Ноль — отправку отменили раньше. */
    private val arrived = HashMap<Long, Long>()

    @Volatile
    private var client = 0

    @Volatile
    private var dead = false

    @Volatile
    private var state = "WaitTdlibParameters"

    /** Первое расхождение с официальным описанием. Тест обязан убедиться, что его нет. */
    @Volatile
    var mismatch: Throwable? = null
        private set

    /** Сколько байт скачано с сервера. */
    val fetched = AtomicLong()

    /** Подменяет ответ на запрос. Null — отвечать как обычно, пустая строка — не отвечать вовсе. */
    @Volatile
    var override: (JsonObject) -> String? = { null }

    init {
        cloud.devices += this
    }

    fun requestsOf(function: String): List<JsonObject> = asked.filter { it.type == function }

    override fun open(): Int {
        state = "WaitTdlibParameters"
        met.clear()
        files.clear()
        return ++client
    }

    override fun receive(timeoutSeconds: Double): String? = inbox.poll((timeoutSeconds * 1000).toLong(), TimeUnit.MILLISECONDS)

    /** Приложение внезапно закрылось. */
    fun kill() {
        dead = true
        session.incrementAndGet()
        cloud.devices -= this
    }

    fun setOnline(online: Boolean) {
        update("updateConnectionState") { typed("state", if (online) "connectionStateReady" else "connectionStateWaitingForNetwork") }
        while (online) send(client, postponed.poll() ?: break)
    }

    private fun setState(name: String, fields: JsonObjectBuilder.() -> Unit = {}) {
        state = name
        update("updateAuthorizationState") { typed("authorization_state", "authorizationState$name", fields) }
    }

    override fun send(client: Int, request: String) {
        val message = Json.parseToJsonElement(request).jsonObject
        // Без связи TDLib не отказывает, а молча ждёт, когда она появится.
        if (!dead && !cloud.online && message.type in NEEDS_NETWORK) {
            postponed += request
            return
        }
        if (!dead) {
            asked += message
            verify { check?.request(message) }
        }
        val replaced = if (dead) null else override(message)
        when {
            dead -> reply(message, error(500, "Request aborted"))
            replaced == "" -> Unit
            replaced != null -> reply(message, Json.parseToJsonElement(replaced).jsonObject)
            message.type == "downloadFile" && cloud.downloadMillis > 0 -> downloadLater(message)
            else -> answer(message)?.let { reply(message, it) }
        }
    }

    private fun reply(message: JsonObject, answer: JsonObject) {
        if (answer.type != "ok") verify { check?.answer(message.type, answer) }
        inbox += JsonObject(answer + listOfNotNull(message["@extra"]?.let { "@extra" to it }, "@client_id" to JsonPrimitive(this.client))).toString()
    }

    /** Выполняет запрос как обычно и возвращает ответ: тест может что-то сделать, прежде чем отдать его. */
    fun handle(message: JsonObject): String = answer(message).toString()

    private fun answer(message: JsonObject): JsonObject? {
        when (message.type) {
            "getAuthorizationState" -> return null.also { setState(state) }
            "setTdlibParameters" -> {
                update("updateOption") {
                    put("name", "unix_time")
                    typed("value", "optionValueInteger") { put("value", cloud.now().epochSecond.toString()) }
                }
                setOnline(cloud.online)
                setState(if (cloud.signedIn) "Ready" else "WaitPhoneNumber")
            }
            "setAuthenticationPhoneNumber" -> setState("WaitCode") {
                typed("code_info", "authenticationCodeInfo") {
                    put("phone_number", message.string("phone_number"))
                    typed("type", "authenticationCodeTypeTelegramMessage") { put("length", 5) }
                }
            }
            "checkAuthenticationCode" -> {
                if (message.string("code") == "00000") return error(400, "PHONE_CODE_INVALID")
                if (cloud.cloudPassword == null) signIn() else setState("WaitPassword") { put("password_hint", "любимый город") }
            }
            "checkAuthenticationPassword" -> if (message.string("password") == cloud.cloudPassword) signIn() else return error(400, "PASSWORD_HASH_INVALID")
            "logOut", "destroy" -> {
                cloud.signedIn = false
                cloud.save()
                setState("LoggingOut")
                setState("Closed")
            }
            "close" -> {
                session.incrementAndGet()
                setState("Closing")
                setState("Closed")
            }
            "getMe" -> return typed("user") {
                val words = cloud.name.split(' ')
                put("id", 777)
                put("first_name", words[0])
                put("last_name", words.getOrElse(1) { "" })
                put("phone_number", "79990000001")
                put("is_premium", true)
            }
            "loadChats" -> {
                val archive = message.obj("chat_list")?.type == "chatListArchive"
                cloud.chats.filter { it.archived == archive }.forEach(::introduce)
                return error(404, "Not Found")
            }
            "getChat" -> return cloud.chats.firstOrNull { it.chatId == message.long("chat_id") && it.chatId in met }?.let(::chat) ?: error(400, "Chat not found")
            "getSupergroup" -> return cloud.chats.firstOrNull { it.number == message.long("supergroup_id") }?.let(::supergroup) ?: error(400, "Supergroup not found")
            "createNewSupergroupChat" -> return cloud.addChat(message.string("title"), message.bool("is_channel")).also(::introduce).let(::chat)
            "sendMessage" -> return sendMessage(message)
            "forwardMessages" -> return forward(message)
            "addChatToList" -> {
                val chat = find(message.long("chat_id")) ?: return error(400, "Chat not found")
                chat.archived = message.obj("chat_list")?.type == "chatListArchive"
                cloud.save()
            }
            "setChatTitle" -> {
                val chat = find(message.long("chat_id")) ?: return error(400, "Chat not found")
                chat.title = message.string("title")
                cloud.save()
                tell(null, "updateChatTitle") {
                    put("chat_id", chat.chatId)
                    put("title", chat.title)
                }
            }
            "searchChatMessages" -> return search(message)
            "getMessage" -> {
                val chat = find(message.long("chat_id")) ?: return error(400, "Chat not found")
                return chat.messages.firstOrNull { it.id == message.long("message_id") }?.let { message(chat, it) } ?: error(404, "Not Found")
            }
            "getMessages" -> {
                val chat = find(message.long("chat_id")) ?: return error(400, "Chat not found")
                val ids = (message["message_ids"] as JsonArray).map { (it as JsonPrimitive).long }
                return typed("messages") {
                    put("total_count", ids.size)
                    // На месте удалённых сообщений стоит null.
                    putJsonArray("messages") { for (id in ids) add(chat.messages.firstOrNull { it.id == id }?.let { message(chat, it) } ?: JsonNull) }
                }
            }
            "setChatMessageAutoDeleteTime" -> {
                val chat = find(message.long("chat_id")) ?: return error(400, "Chat not found")
                chat.autoDelete = message.long("message_auto_delete_time").toInt()
                cloud.save()
                cloud.devices.forEach { device ->
                    device.update("updateChatMessageAutoDeleteTime") {
                        put("chat_id", chat.chatId)
                        put("message_auto_delete_time", chat.autoDelete)
                    }
                }
            }
            "deleteMessages" -> {
                val chat = find(message.long("chat_id")) ?: return error(400, "Chat not found")
                val asked = (message["message_ids"] as JsonArray).map { (it as JsonPrimitive).long }
                // Удаление сообщения, которое ещё уходит, отменяет отправку. А если оно только что дошло, TDLib сама понимает, о чём речь.
                val ids = synchronized(arrived) { asked + asked.filter { it <= lastTemporary.get() }.mapNotNull { id -> arrived.putIfAbsent(id, 0) } }
                deleteByHand(chat, ids)
            }
            "getInstalledBackgrounds" -> return typed("backgrounds") { putJsonArray("backgrounds") { cloud.papers.filter { it.listed }.forEach { add(background(it)) } } }
            "searchBackground" -> return cloud.papers.firstOrNull { it.name == message.string("name") }?.let(::background) ?: error(400, "WALLPAPER_INVALID")
            "downloadFile" -> return message.long("file_id").let { id -> if (id >= PAPERS) paperFile(id - PAPERS, ready = true) else if (id >= FACES) downloadFace(id) else download(message) }
            "readFilePart" -> return readPart(message)
            "deleteFile" -> downloaded -= message.long("file_id")
        }
        return typed("ok")
    }

    /** Хозяин зашёл в обычный Telegram и удалил сообщения оттуда, мимо приложения. */
    fun deleteByHand(chat: FakeChat, ids: Collection<Long>) {
        ids.forEach { cloud.delete(chat, it) }
        tell(null, "updateDeleteMessages") {
            put("chat_id", chat.chatId)
            putJsonArray("message_ids") { ids.forEach { add(it) } }
            put("is_permanent", true)
            put("from_cache", false)
        }
    }

    /** Удалил группу целиком. Библиотека ещё помнит, что такая была, но пользователь в ней больше не состоит. */
    fun deleteByHand(chat: FakeChat) {
        chat.status = "chatMemberStatusBanned"
        cloud.save()
        tell(null, "updateSupergroup") { put("supergroup", supergroup(chat)) }
    }

    /** Сменил логотип группы. */
    fun setPhoto(chat: FakeChat, photo: ByteArray?) {
        chat.photo = photo?.let(Base64.getEncoder()::encodeToString)
        cloud.save()
        tell(null, "updateChatPhoto") {
            put("chat_id", chat.chatId)
            put("photo", face(chat) ?: JsonNull)
        }
    }

    /** Рассказывает о перемене всем устройствам, кроме одного. */
    private fun tell(except: FakeTdlib?, type: String, fields: JsonObjectBuilder.() -> Unit) = cloud.devices.filter { it !== except }.forEach { it.update(type, fields) }

    private fun signIn() {
        cloud.signedIn = true
        cloud.save()
        setState("Ready")
    }

    private fun sendMessage(message: JsonObject): JsonObject {
        val chat = find(message.long("chat_id")) ?: return error(400, "Chat not found")
        val content = message.obj("input_message_content")!!
        if (content.type != "inputMessageDocument") return error(400, "Сейф отправляет только документы")
        val file = File(content.obj("document")!!.obj("document")!!.string("path"))
        if (!file.exists()) return error(400, "Can't get stat about the file")
        val fate = cloud.fateOf(file.name)
        if (fate is Fate.Refuse && fate.atOnce) return error(fate.code, fate.text)
        val id = lastTemporary.incrementAndGet()
        val number = lastFile.incrementAndGet()
        val turn = session.get()
        thread(isDaemon = true) {
            try {
                fly(id, number, chat, file, fate, turn)
            } catch (_: IOException) {
                // Поддельному серверу негде хранить файл: он лежит в этом же телефоне.
            }
        }
        return typed("message") {
            put("id", id)
            put("chat_id", chat.chatId)
            typed("sending_state", "messageSendingStatePending")
            document(file.name, number, file.length())
        }
    }

    private fun fly(id: Long, number: Long, chat: FakeChat, file: File, fate: Fate, turn: Long) {
        val size = file.length()
        var done = minOf(cloud.parts[file.path] ?: 0, size)
        fun progress() = update("updateFile") {
            typed("file", "file") {
                put("id", number)
                put("size", size)
                typed("remote", "remoteFile") {
                    put("uploaded_size", done)
                    put("is_uploading_completed", done == size)
                }
            }
        }
        progress()
        while (done < size) {
            if (cloud.bytesPerSecond != Long.MAX_VALUE) Thread.sleep(200)
            if (dead || session.get() != turn || synchronized(arrived) { id in arrived }) return
            if (!cloud.online) {
                Thread.sleep(20)
                continue
            }
            val edge = (fate as? Fate.StopAt)?.bytes ?: Long.MAX_VALUE
            if (done >= edge) return
            done = minOf(size, edge, done + if (cloud.bytesPerSecond == Long.MAX_VALUE) size else maxOf(1, cloud.bytesPerSecond / 5))
            cloud.parts[file.path] = done
            progress()
        }
        Thread.sleep(1)
        if (dead || session.get() != turn) return
        if (fate is Fate.Refuse) return update("updateMessageSendFailed") {
            put("old_message_id", id)
            typed("error", "error") {
                put("code", fate.code)
                put("message", fate.text)
            }
            typed("message", "message") {
                put("id", id)
                put("chat_id", chat.chatId)
                typed("sending_state", "messageSendingStateFailed") { put("retry_after", fate.retryAfter) }
            }
        }
        val message = synchronized(arrived) {
            if (id in arrived || !file.exists()) return
            cloud.accept(chat, file, (fate as? Fate.Cut)?.bytes ?: 0).also { arrived[id] = it.id }
        }
        cloud.devices.filter { it !== this }.forEach { device -> device.update("updateNewMessage") { put("message", device.message(chat, message)) } }
        if (fate != Fate.LoseAnswer) update("updateMessageSendSucceeded") {
            put("old_message_id", id)
            put("message", message(chat, message))
        }
    }

    private fun forward(message: JsonObject): JsonObject {
        val to = find(message.long("chat_id")) ?: return error(400, "Chat not found")
        val from = find(message.long("from_chat_id")) ?: return error(400, "Chat not found")
        cloud.copyRefusal?.let { (code, text) -> return error(code, text) }
        val ids = (message["message_ids"] as JsonArray).map { (it as JsonPrimitive).long }
        if (ids.size > 100 || ids.zipWithNext().any { (a, b) -> a >= b }) return error(400, "Message identifiers must be in a strictly increasing order")
        return typed("messages") {
            put("total_count", ids.size)
            putJsonArray("messages") {
                for (id in ids) {
                    val original = from.messages.firstOrNull { it.id == id }
                    if (original == null) {
                        add(JsonNull)
                        continue
                    }
                    val temporary = lastTemporary.incrementAndGet()
                    thread(isDaemon = true) { land(temporary, from, original, to) }
                    add(typed("message") {
                        put("id", temporary)
                        put("chat_id", to.chatId)
                        typed("sending_state", "messageSendingStatePending")
                        document(original.name, lastFile.incrementAndGet(), original.size)
                    })
                }
            }
        }
    }

    /** Копия доходит не сразу. */
    private fun land(temporary: Long, from: FakeChat, original: FakeMessage, to: FakeChat) {
        Thread.sleep(5)
        if (dead) return
        val copy = cloud.copy(from, original, to) ?: return update("updateMessageSendFailed") {
            put("old_message_id", temporary)
            typed("error", "error") {
                put("code", 400)
                put("message", "MESSAGE_ID_INVALID")
            }
            typed("message", "message") {
                put("id", temporary)
                put("chat_id", to.chatId)
                typed("sending_state", "messageSendingStateFailed")
            }
        }
        cloud.devices.filter { it !== this }.forEach { device -> device.update("updateNewMessage") { put("message", device.message(to, copy)) } }
        update("updateMessageSendSucceeded") {
            put("old_message_id", temporary)
            put("message", message(to, copy))
        }
    }

    private fun search(message: JsonObject): JsonObject {
        val chat = find(message.long("chat_id")) ?: return error(400, "Chat not found")
        val from = message.long("from_message_id")
        val limit = message.long("limit").toInt()
        val page = chat.messages.filter { from == 0L || it.id < from }.sortedByDescending { it.id }.take(limit)
        return typed("foundChatMessages") {
            put("total_count", chat.messages.size)
            putJsonArray("messages") { page.forEach { add(message(chat, it)) } }
            put("next_from_message_id", if (page.size < limit) 0 else page.last().id)
        }
    }

    /** Файл качается одним потоком: новый запрос обрывает прежний. */
    private fun downloadLater(message: JsonObject) {
        val id = message.long("file_id")
        val own = System.nanoTime()
        downloads[id] = own
        thread(isDaemon = true) {
            Thread.sleep(cloud.downloadMillis)
            reply(message, if (downloads[id] == own) download(message) else error(200, "Canceled by another downloadFile request"))
        }
    }

    private fun download(message: JsonObject): JsonObject {
        val id = message.long("file_id")
        val (chat, stored) = files[id] ?: return error(400, "Invalid file identifier")
        if (!cloud.fileOf(chat, stored.id).exists()) return error(400, "FILE_REFERENCE_EXPIRED")
        val limit = message.long("limit")
        fetched.addAndGet(if (limit == 0L) stored.size else minOf(limit, stored.size - message.long("offset")))
        downloaded += id
        return typed("file") {
            put("id", id)
            put("size", stored.size)
            typed("local", "localFile") { put("is_downloading_completed", limit == 0L) }
        }
    }

    private fun downloadFace(id: Long): JsonObject = faceFile(cloud.chats.first { FACES + it.number % 1_000_000 == id }, ready = true)

    private fun readPart(message: JsonObject): JsonObject {
        val id = message.long("file_id")
        if (id >= PAPERS) return typed("data") { put("data", Base64.getEncoder().encodeToString(contentOf(id - PAPERS))) }
        if (id >= FACES) return typed("data") { put("data", cloud.chats.first { FACES + it.number % 1_000_000 == id }.photo!!) }
        val (chat, stored) = files[id]?.takeIf { id in downloaded } ?: return error(400, "File is not downloaded")
        val data = RandomAccessFile(cloud.fileOf(chat, stored.id), "r").use { file ->
            file.seek(message.long("offset"))
            ByteArray(minOf(message.long("count"), file.length() - file.filePointer).toInt()).also(file::readFully)
        }
        return typed("data") { put("data", Base64.getEncoder().encodeToString(data)) }
    }

    /** В удалённой группе ничего ни прочитать, ни отправить. */
    private fun find(chatId: Long) = if (chatId in met) cloud.chats.firstOrNull { it.chatId == chatId && it.status != "chatMemberStatusBanned" } else null

    private fun introduce(chat: FakeChat) {
        met += chat.chatId
        update("updateSupergroup") { put("supergroup", supergroup(chat)) }
        update("updateNewChat") { put("chat", chat(chat)) }
    }

    private fun chat(chat: FakeChat) = typed("chat") {
        put("id", chat.chatId)
        put("title", chat.title)
        put("message_auto_delete_time", chat.autoDelete)
        typed("permissions", "chatPermissions") { put("can_send_documents", true) }
        typed("type", "chatTypeSupergroup") {
            put("supergroup_id", chat.number)
            put("is_channel", chat.channel)
        }
        face(chat)?.let { put("photo", it) }
    }

    /** Обои, какими их описывает TDLib. */
    private fun background(paper: FakePaper) = typed("background") {
        val number = cloud.papers.indexOf(paper)
        put("id", (5_000_000_000_000 + number).toString())
        put("is_default", true)
        put("is_dark", paper.dark)
        put("name", paper.name)
        if (paper.content.isNotEmpty()) typed("document", "document") {
            put("file_name", "pattern.tgv")
            put("mime_type", if (paper.isPattern) "application/x-tgwallpattern" else "image/jpeg")
            if (paper.small.isNotEmpty()) typed("thumbnail", "thumbnail") {
                typed("format", "thumbnailFormatPng")
                put("width", 155)
                put("height", 320)
                put("file", paperFile(number * 2L + 1))
            }
            put("document", paperFile(number * 2L))
        }
        typed("type", if (paper.content.isEmpty()) "backgroundTypeFill" else if (paper.isPattern) "backgroundTypePattern" else "backgroundTypeWallpaper") {
            if (paper.content.isNotEmpty() && !paper.isPattern) put("is_blurred", paper.blurred)
            if (paper.content.isNotEmpty()) put("is_moving", false)
            if (paper.isPattern) {
                put("intensity", paper.intensity)
                put("is_inverted", paper.inverted)
            }
            if (paper.isPattern || paper.content.isEmpty()) when (paper.colors.size) {
                1 -> typed("fill", "backgroundFillSolid") { put("color", paper.colors[0]) }
                2 -> typed("fill", "backgroundFillGradient") {
                    put("top_color", paper.colors[0])
                    put("bottom_color", paper.colors[1])
                    put("rotation_angle", paper.angle)
                }
                else -> typed("fill", "backgroundFillFreeformGradient") { putJsonArray("colors") { paper.colors.forEach { add(it) } } }
            }
        }
    }

    private fun contentOf(file: Long) = cloud.papers[(file / 2).toInt()].let { if (file % 2 == 1L) it.small else it.content }

    private fun paperFile(file: Long, ready: Boolean = false) = typed("file") {
        put("id", PAPERS + file)
        put("size", contentOf(file).size)
        typed("local", "localFile") { put("is_downloading_completed", ready) }
    }

    /** Логотип группы, каким его описывает TDLib. */
    private fun face(chat: FakeChat): JsonObject? = if (chat.photo == null) null else typed("chatPhotoInfo") {
        put("small", faceFile(chat))
        put("big", faceFile(chat))
    }

    private fun faceFile(chat: FakeChat, ready: Boolean = false) = typed("file") {
        put("id", FACES + chat.number % 1_000_000)
        typed("local", "localFile") { put("is_downloading_completed", ready) }
        typed("remote", "remoteFile") { put("unique_id", "face-${chat.photo.hashCode()}") }
    }

    private fun supergroup(chat: FakeChat) = typed("supergroup") {
        put("id", chat.number)
        typed("status", chat.status)
        put("member_count", chat.members)
        put("is_channel", chat.channel)
        if (chat.address.isNotEmpty()) typed("usernames", "usernames") { putJsonArray("active_usernames") { add(chat.address) } }
    }

    @Synchronized
    private fun message(chat: FakeChat, message: FakeMessage): JsonObject {
        val number = files.entries.firstOrNull { it.value.second.id == message.id && it.value.first === chat }?.key ?: lastFile.incrementAndGet().also { files[it] = chat to message }
        return typed("message") {
            put("id", message.id)
            put("chat_id", chat.chatId)
            put("is_outgoing", message.mine)
            put("date", message.date)
            document(message.name, number, message.size)
        }
    }

    private fun JsonObjectBuilder.document(name: String, file: Long, size: Long) = typed("content", "messageDocument") {
        typed("document", "document") {
            put("file_name", name)
            put("mime_type", "application/octet-stream")
            typed("document", "file") {
                put("id", file)
                put("size", size)
            }
        }
    }

    private fun error(code: Int, text: String) = typed("error") {
        put("code", code)
        put("message", text)
    }

    private fun typed(type: String, fields: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        put("@type", type)
        fields()
    }

    private fun JsonObjectBuilder.typed(name: String, type: String, fields: JsonObjectBuilder.() -> Unit = {}) {
        putJsonObject(name) {
            put("@type", type)
            fields()
        }
    }

    private fun update(type: String, fields: JsonObjectBuilder.() -> Unit) {
        val update = typed(type, fields)
        verify { check?.update(update) }
        if (!dead) inbox += JsonObject(update + ("@client_id" to JsonPrimitive(client))).toString()
    }

    private fun verify(action: () -> Unit) {
        try {
            action()
        } catch (e: Throwable) {
            if (mismatch == null) mismatch = e
        }
    }

    private companion object {
        val NEEDS_NETWORK = setOf("searchChatMessages", "downloadFile", "deleteMessages", "getMessages", "createNewSupergroupChat", "forwardMessages", "getInstalledBackgrounds", "searchBackground")

        /** С этого номера начинаются файлы с логотипами групп. */
        const val FACES = 1_000_000_000L

        /** А с этого — рисунки обоев. */
        const val PAPERS = 1_500_000_000L
    }
}
