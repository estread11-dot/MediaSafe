package com.mediasafe.app.telegram

import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.vault.DocName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Файл архива, который лежит в группе. */
data class StoredFile(val name: DocName, val messageId: Long, val size: Long, val date: Instant)

/**
 * Страница списка файлов, от новых к старым.
 *
 * @param files файлы архива на этой странице. Чужие в неё не попадают.
 * @param newest самое новое сообщение на странице, ноль — страница пуста.
 * @param next с какого сообщения продолжать. Ноль — дальше ничего нет.
 */
class StoredPage(val files: List<StoredFile>, val newest: Long, val next: Long)

/**
 * Что скопировалось из одной группы в другую.
 *
 * @param error почему не всё. Null, если дошло всё, что ещё было на месте.
 */
class CopyResult(val files: List<StoredFile>, val error: TdError?)

/** Чем закончилась отправка. */
sealed interface SendResult {
    /** Telegram подтвердил: сообщение с файлом есть в группе. */
    data class Sent(val messageId: Long, val storedSize: Long) : SendResult
    data class Refused(val refusal: Refusal) : SendResult

    /** Сеанс оборвался, и чем всё кончилось, неизвестно. Перед повтором надо поискать файл в группе. */
    data object Unknown : SendResult

    /** Файл стал не нужен, и отправку отменили. */
    data object Dropped : SendResult
}

/**
 * Складывает зашифрованные файлы в группу и достаёт их оттуда через TDLib. Что внутри файлов, хранилище не
 * знает. Библиотека сама режет большой файл на части и после обрыва продолжает с того места, где остановилась.
 */
class Depot(private val td: TdClient, private val account: Account, private val chats: Chats, private val scope: CoroutineScope, private val stall: Duration = Duration.ofMinutes(5)) {

    private class Outcome(val message: JsonObject?, val error: TdError?, val retryAfter: Double)
    private class InCloud(val id: Long, val size: Long)

    /**
     * Библиотека качает файл одним потоком: новый запрос обрывает прежний. Видео могут и смотреть, и сохранять
     * одновременно, поэтому к каждому файлу стоит очередь.
     */
    private class Line(val turn: Mutex = Mutex(), val users: AtomicInteger = AtomicInteger())

    private val outcomes = ConcurrentHashMap<Pair<Long, Long>, Outcome>()

    /** Отменённые отправки. Если такой файл всё-таки дойдёт, из группы его надо убрать. */
    private val dropped: MutableSet<Pair<Long, Long>> = ConcurrentHashMap.newKeySet()
    private val lines = ConcurrentHashMap<Pair<Long, Long>, Line>()
    private val uploaded = ConcurrentHashMap<Long, Long>()
    private val files = ConcurrentHashMap<Pair<Long, Long>, InCloud>()

    /** Растёт, когда пришло хоть что-то новое: ответ, продвижение или перемена связи. */
    private val news = MutableStateFlow(0L)

    private val arrived = CopyOnWriteArrayList<(Long, StoredFile) -> Unit>()
    private val vanished = CopyOnWriteArrayList<(Long, List<Long>) -> Unit>()

    init {
        td.on("updateMessageSendSucceeded") { settle(it, null) }
        td.on("updateMessageSendFailed") { settle(it, it.obj("error")) }
        td.on("updateFile") { update ->
            val file = update.obj("file") ?: return@on
            uploaded[file.long("id")] = file.obj("remote")?.long("uploaded_size") ?: return@on
            announce()
        }
        td.on("updateNewMessage") { update ->
            val message = update.obj("message")?.takeIf { it.isOnServer } ?: return@on
            stored(message)?.let { file -> arrived.forEach { it(message.long("chat_id"), file) } }
        }
        td.on("updateDeleteMessages") { update ->
            // Библиотека так же сообщает и о том, что просто забыла сообщение у себя.
            if (!update.bool("is_permanent") || update.bool("from_cache")) return@on
            val messages = (update["message_ids"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.longOrNull }
            vanished.forEach { it(update.long("chat_id"), messages) }
        }
        scope.launch {
            account.state.collect { state ->
                // Номера файлов живут до закрытия сеанса: в следующем под ними окажутся другие.
                if (state !is SignIn.Ready) files.clear()
                announce()
            }
        }
        scope.launch { account.online.collect { announce() } }
    }

    /** В группе появился файл архива: его прислало другое устройство. */
    fun onArrived(listener: (Long, StoredFile) -> Unit) {
        arrived += listener
    }

    /** Сообщения удалили из группы. */
    fun onVanished(listener: (Long, List<Long>) -> Unit) {
        vanished += listener
    }

    private fun settle(update: JsonObject, error: JsonObject?) {
        val message = update.obj("message")
        // Временные номера сообщений в разных чатах бывают одинаковыми, поэтому рядом всегда номер чата.
        val place = (message?.long("chat_id") ?: 0) to update.long("old_message_id")
        if (dropped.remove(place)) {
            if (error == null && message != null) scope.launch { drop(place.first, message.long("id")) }
            return
        }
        outcomes[place] = Outcome(
            message.takeIf { error == null },
            error?.let { TdError(it.long("code").toInt(), it.string("message")) },
            message?.obj("sending_state")?.double("retry_after") ?: 0.0,
        )
        announce()
    }

    /** Отказ «такой группы нет» после этого значит, что её и правда нет, а не что список чатов ещё не загружен. */
    private suspend fun meet(chatId: Long) {
        if (!chats.know(chatId)) throw TdError(400, "Chat not found")
    }

    /** @param wanted ложь, как только файл стал не нужен: его удалили, пока он уходил. */
    suspend fun send(chatId: Long, file: File, wanted: StateFlow<Boolean>, progress: (Long) -> Unit): SendResult {
        uploaded.clear()
        val message = try {
            meet(chatId)
            td.call("sendMessage") {
                put("chat_id", chatId)
                putTyped("options", "messageSendOptions") { put("disable_notification", true) }
                putTyped("input_message_content", "inputMessageDocument") {
                    putTyped("document", "inputDocument") {
                        putTyped("document", "inputFileLocal") { put("path", file.path) }
                        // Telegram не должен угадывать, что внутри, и тем более делать миниатюру.
                        put("disable_content_type_detection", true)
                    }
                }
            }
        } catch (e: TdError) {
            return SendResult.Refused(Refusal.of(e))
        }
        return follow(chatId to message.long("id"), fileOf(message)?.long("id") ?: 0, file.length(), wanted, progress)
    }

    /** Отправка живёт в самой библиотеке. Если наша работа прервётся, дошёл ли файл, в следующий раз покажет группа. */
    private suspend fun follow(message: Pair<Long, Long>, fileId: Long, size: Long, wanted: StateFlow<Boolean>, progress: (Long) -> Unit): SendResult {
        var seen = -1L
        var quietSince = System.nanoTime()
        while (true) {
            // Номер новости берём до проверок: всё, что случится после них, мы не пропустим.
            val signal = news.value
            outcomes.remove(message)?.let { outcome ->
                outcome.error?.let { return SendResult.Refused(Refusal.of(it, outcome.retryAfter)) }
                return SendResult.Sent(outcome.message!!.long("id"), fileOf(outcome.message)?.long("size") ?: 0)
            }
            if (!wanted.value) {
                // Удаление неотправленного сообщения отменяет и саму отправку. Если оно успело уйти, исчезнет из группы.
                dropped += message
                drop(message.first, message.second)
                outcomes.remove(message)?.message?.let { drop(message.first, it.long("id")) }
                return SendResult.Dropped
            }
            if (account.state.value !is SignIn.Ready) return SendResult.Unknown
            val now = uploaded[fileId] ?: 0
            if (now != seen || !account.online.value) {
                quietSince = System.nanoTime()
                if (now != seen) progress(minOf(size, now.also { seen = it }))
            }
            val left = stall.toMillis() - (System.nanoTime() - quietSince) / 1_000_000
            if (left <= 0) {
                // Связь есть, а дело стоит. Начинаем новый сеанс и смотрим в самой группе.
                account.restart()
                return SendResult.Unknown
            }
            withTimeoutOrNull(left) { merge(news.filter { it != signal }, wanted.filter { !it }).first() }
        }
    }

    private suspend fun drop(chatId: Long, messageId: Long) = try {
        delete(chatId, listOf(messageId))
    } catch (e: TdError) {
        ErrorLog.write("Отмена отправки", e)
    }

    /** Файлы архива от новых к старым. */
    suspend fun page(chatId: Long, from: Long): StoredPage {
        meet(chatId)
        val answer = td.call("searchChatMessages") {
            put("chat_id", chatId)
            put("query", "")
            put("from_message_id", from)
            put("offset", 0)
            put("limit", 100)
            putTyped("filter", "searchMessagesFilterDocument")
        }
        val messages = answer.list("messages")
        return StoredPage(messages.filter { it.isOnServer }.mapNotNull(::stored), messages.maxOfOrNull { it.long("id") } ?: 0, answer.long("next_from_message_id"))
    }

    /** Ищет файл, отправка которого оборвалась. Имена случайные, поэтому ошибиться нельзя. */
    suspend fun find(chatId: Long, name: DocName, since: Instant): StoredFile? {
        var from = 0L
        while (true) {
            val page = page(chatId, from)
            page.files.firstOrNull { it.name == name }?.let { return it }
            if (page.next == 0L || page.files.any { it.date < since - CLOCK_SLACK }) return null
            from = page.next
        }
    }

    /** Есть ли в группе все эти сообщения с файлами. */
    suspend fun has(chatId: Long, messages: Collection<Long>): Boolean {
        meet(chatId)
        return messages.chunked(100).all { portion ->
            // На месте удалённого сообщения Telegram возвращает пустоту.
            val answer = td.call("getMessages") {
                put("chat_id", chatId)
                putJsonArray("message_ids") { portion.forEach { add(it) } }
            }
            (answer["messages"] as? JsonArray).orEmpty().count { it is JsonObject && fileOf(it) != null } == portion.size
        }
    }

    suspend fun sizeOf(chatId: Long, messageId: Long): Long = fileIn(chatId, messageId).size

    private fun lineOf(chatId: Long, messageId: Long) = lines.computeIfAbsent(chatId to messageId) { Line() }

    /** Файл понадобился. Пока его держит хоть кто-то, временная копия не стирается. */
    fun hold(chatId: Long, messageId: Long) {
        lineOf(chatId, messageId).users.incrementAndGet()
    }

    /**
     * Читает кусок файла прямо из Telegram, не скачивая остальное.
     *
     * @param quiet про запас: всё, что нужно сейчас, скачивается раньше.
     */
    suspend fun read(chatId: Long, messageId: Long, offset: Long, count: Int, quiet: Boolean = false): ByteArray = lineOf(chatId, messageId).turn.withLock {
        val file = fileIn(chatId, messageId)
        td.call("downloadFile") {
            put("file_id", file.id)
            put("priority", if (quiet) 1 else 16)
            put("offset", offset)
            put("limit", count)
            put("synchronous", true)
        }
        val part = td.call("readFilePart") {
            put("file_id", file.id)
            put("offset", offset)
            put("count", count)
        }
        Base64.getDecoder().decode(part.string("data")).also { if (it.size != count) throw TdError(0, "Файл пришёл не целиком") }
    }

    /** Файл больше не нужен тому, кто его держал. После последнего стирается временная копия, которую оставила себе библиотека. */
    suspend fun release(chatId: Long, messageId: Long) {
        val line = lineOf(chatId, messageId)
        if (line.users.decrementAndGet() > 0) return
        line.turn.withLock {
            // Пока ждали, файл мог понадобиться кому-то ещё.
            val file = files[chatId to messageId]
            if (line.users.get() > 0 || file == null) return
            try {
                td.call("deleteFile") { put("file_id", file.id) }
            } catch (_: TdError) {
                // Копия зашифрована, так что может и полежать. Её сотрёт общая уборка.
            }
        }
    }

    suspend fun delete(chatId: Long, messages: Collection<Long>) {
        meet(chatId)
        for (portion in messages.chunked(100)) td.call("deleteMessages") {
            put("chat_id", chatId)
            putJsonArray("message_ids") { portion.forEach { add(it) } }
            put("revoke", true)
        }
    }

    /**
     * Копирует сообщения с файлами в другую группу. Это делает сам Telegram, заново ничего не загружается.
     *
     * @param messages не больше ста.
     */
    suspend fun copy(from: Long, messages: Collection<Long>, to: Long): CopyResult {
        meet(from)
        meet(to)
        // Копировать библиотека умеет только сообщения, которые уже видела, и только по порядку.
        val known = td.call("getMessages") {
            put("chat_id", from)
            putJsonArray("message_ids") { messages.sorted().forEach { add(it) } }
        }
        val ready = known.list("messages").filter { fileOf(it) != null }.map { it.long("id") }.sorted()
        if (ready.isEmpty()) return CopyResult(emptyList(), null)
        val answer = td.call("forwardMessages") {
            put("chat_id", to)
            put("from_chat_id", from)
            putJsonArray("message_ids") { ready.forEach { add(it) } }
            putTyped("options", "messageSendOptions") { put("disable_notification", true) }
            put("send_copy", true)
            put("remove_caption", true)
        }
        val copied = ArrayList<StoredFile>()
        var error: TdError? = null
        for (message in answer.list("messages")) {
            if (message.isOnServer) {
                stored(message)?.let(copied::add)
                continue
            }
            val outcome = settled(to to message.long("id"))
            if (outcome == null) {
                // Чем кончилось, неизвестно. Покажет сама группа, когда её просмотрят снова.
                error = error ?: TdError(0, "Нет ответа")
                break
            }
            if (outcome.error != null) error = error ?: outcome.error else outcome.message?.let(::stored)?.let(copied::add)
        }
        return CopyResult(copied, error)
    }

    /** Ждёт, пока Telegram подтвердит сообщение. Null, если не дождались. */
    private suspend fun settled(place: Pair<Long, Long>): Outcome? {
        val end = System.nanoTime() + COPY_NANOS
        while (true) {
            val signal = news.value
            outcomes.remove(place)?.let { return it }
            val left = (end - System.nanoTime()) / 1_000_000
            if (account.state.value !is SignIn.Ready || left <= 0) return null
            withTimeoutOrNull(left) { news.first { it != signal } }
        }
    }

    /** Скачивает небольшой файл целиком: логотип группы или рисунок обоев. Копия, которую оставила себе библиотека, тут же стирается. */
    suspend fun download(fileId: Long): ByteArray {
        val file = td.call("downloadFile") {
            put("file_id", fileId)
            put("priority", 1)
            put("offset", 0)
            put("limit", 0)
            put("synchronous", true)
        }
        if (file.obj("local")?.bool("is_downloading_completed") != true) throw TdError(0, "Файл не скачался")
        val content = td.call("readFilePart") {
            put("file_id", fileId)
            put("offset", 0)
            put("count", 0)
        }
        try {
            td.call("deleteFile") { put("file_id", fileId) }
        } catch (_: TdError) {
            // Копию сотрёт общая уборка.
        }
        return Base64.getDecoder().decode(content.string("data"))
    }

    private suspend fun fileIn(chatId: Long, messageId: Long): InCloud {
        files[chatId to messageId]?.let { return it }
        meet(chatId)
        val message = td.call("getMessage") {
            put("chat_id", chatId)
            put("message_id", messageId)
        }
        val file = fileOf(message) ?: throw TdError(404, "Not Found")
        return InCloud(file.long("id"), file.long("size")).also { files[chatId to messageId] = it }
    }

    private fun stored(message: JsonObject): StoredFile? {
        val document = message.obj("content")?.takeIf { it.type == "messageDocument" }?.obj("document") ?: return null
        val name = DocName.parse(document.string("file_name")) ?: return null
        return StoredFile(name, message.long("id"), document.obj("document")?.long("size") ?: return null, Instant.ofEpochSecond(message.long("date")))
    }

    private fun fileOf(message: JsonObject): JsonObject? = message.obj("content")?.obj("document")?.obj("document")

    private fun announce() = news.update { it + 1 }

    private companion object {
        /** Часы телефона могут врать на несколько минут. */
        val CLOCK_SLACK: Duration = Duration.ofMinutes(10)

        /** Копия внутри Telegram появляется за секунду. Дольше ждать стоит, только если пропала связь. */
        const val COPY_NANOS = 60_000_000_000L
    }
}
