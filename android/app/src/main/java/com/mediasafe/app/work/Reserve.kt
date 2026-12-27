package com.mediasafe.app.work

import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.telegram.Account
import com.mediasafe.app.telegram.Chats
import com.mediasafe.app.telegram.Depot
import com.mediasafe.app.telegram.Refusal
import com.mediasafe.app.telegram.SignIn
import com.mediasafe.app.telegram.StoredFile
import com.mediasafe.app.telegram.TdError
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.Catalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Как поживает страховка группы.
 *
 * @param left сколько файлов ещё не скопировано.
 * @param isLost запасной группы больше нет или в неё нельзя отправлять.
 * @param trouble почему копирование стоит. Null, если всё идёт.
 */
data class ReserveView(val left: Int = 0, val isLost: Boolean = false, val trouble: Refusal? = null)

/**
 * Страховка от случайного удаления. Каждый файл архива копируется в запасную закрытую группу, копию делает сам
 * Telegram, поэтому заново ничего не загружается. Если файл пропал из основной группы, а в запасной он есть,
 * значит, его удалили мимо приложения, и он возвращается.
 *
 * Удаление из самого приложения сначала стирает запасную копию и только потом основную. По этому порядку и другие
 * устройства видят, что удалили нарочно.
 *
 * @param haste во сколько раз быстрее идут ожидания. Меняется только в тестах, вместе с часами.
 */
class Reserve(
    private val catalog: Catalog, private val account: Account, private val chats: Chats, private val depot: Depot, private val synchronizer: Synchronizer,
    private val now: () -> Instant, private val haste: Int,
) {
    private val bell = Channel<Unit>(Channel.CONFLATED)

    /** Копирование и удаление не должны пересекаться: иначе копия легла бы в группу уже после удаления. */
    private val turn = Mutex()

    /** Какую запасную группу и когда просмотрели. */
    private val scanned = ConcurrentHashMap<Long, Pair<Long, Instant>>()
    private val noticed = ConcurrentHashMap<Long, Instant>()

    /** Когда ещё раз просмотреть группу после возвращения: другое устройство могло возвращать то же самое. */
    private val tidying = ConcurrentHashMap<Long, Instant>()

    /**
     * С какого времени файла нет в запасной группе. Так начинается и удаление на другом устройстве: за запасной
     * копией вот-вот исчезнет основная. Скопировать её в это мгновение снова значило бы потом вернуть удалённое,
     * поэтому сразу копируется только то, что отправило само это приложение.
     */
    private val absent = ConcurrentHashMap<String, Instant>()
    private val _views = MutableStateFlow<Map<Long, ReserveView>>(emptyMap())

    /** Telegram попросил подождать. */
    @Volatile
    private var busyUntil = Instant.EPOCH

    /** В группу вернулись файлы, которые удалили мимо приложения. Второе значение — сколько это материалов. */
    var restored: (Long, Int) -> Unit = { _, _ -> }
    val views: StateFlow<Map<Long, ReserveView>> = _views.asStateFlow()

    init {
        depot.onArrived { chat, file ->
            // Копию сделало другое устройство.
            ownerOf(chat)?.let { learn(it.chatId, listOf(file)) }
            wake()
        }
        depot.onVanished { chat, messages ->
            ownerOf(chat)?.let { owner ->
                val gone = messages.toSet()
                catalog.change(owner.chatId) { archive -> archive.copy(copies = archive.copies.filterValues { it !in gone }) }
            }
            wake()
        }
    }

    fun viewOf(chatId: Long): ReserveView = _views.value[chatId] ?: ReserveView()

    fun wake() {
        bell.trySend(Unit)
    }

    /** Файл отправило это приложение: он новый, и ждать с его копией нечего. */
    fun note(file: StoredFile) {
        absent[file.name.toString()] = Instant.EPOCH
        wake()
    }

    /** Архив заперли: всё, что о нём помнили, забываем. */
    fun close() {
        scanned.clear()
        noticed.clear()
        tidying.clear()
        absent.clear()
        _views.value = emptyMap()
    }

    suspend fun run() {
        while (true) {
            var soon = false
            if (catalog.state.value != null && account.state.value is SignIn.Ready && account.online.value && now() >= busyUntil) {
                for (archive in catalog.all) if (archive.isComplete && archive.reserveId != 0L) soon = care(archive.chatId, archive.reserveId) || soon
            }
            withTimeoutOrNull((if (soon) GRACE else LOOK_EVERY).toMillis() / haste) { bell.receive() }
        }
    }

    /** Правда, если скоро надо посмотреть снова. */
    private suspend fun care(chatId: Long, reserve: Long): Boolean = turn.withLock {
        try {
            val session = catalog.session
            if (!scan(chatId, reserve, session)) return false
            val soon = giveBack(chatId, reserve, session)
            return copy(chatId, reserve, session) || soon
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val refusal = if (e is TdError) Refusal.of(e) else Refusal(Refusal.Reason.REJECTED, e.message.orEmpty())
            if (refusal.reason == Refusal.Reason.BUSY) busyUntil = now().plusMillis(if (refusal.retryAfterSeconds > 0) (refusal.retryAfterSeconds * 1000).toLong() else LOOK_EVERY.toMillis())
            if (refusal.reason != Refusal.Reason.NETWORK) {
                ErrorLog.write("Запасная группа", e)
                show(chatId, viewOf(chatId).copy(trouble = refusal))
            }
            return false
        }
    }

    /** Узнаёт, что лежит в запасной группе. Один раз за запуск и раз в сутки. */
    private suspend fun scan(chatId: Long, reserve: Long, session: Int): Boolean {
        val moment = now()
        val last = scanned[chatId]
        if (last != null && last.first == reserve && Duration.between(last.second, moment) < SCAN_EVERY && !viewOf(chatId).isLost) return true
        if (chats.find(reserve)?.canSend != true) {
            show(chatId, ReserveView(isLost = true))
            return false
        }
        val copies = HashMap<String, Long>()
        val extra = ArrayList<Long>()
        var newest = 0L
        var from = 0L
        while (true) {
            val page = depot.page(reserve, from)
            newest = maxOf(newest, page.newest)
            for (file in page.files) {
                val name = file.name.toString()
                // Два устройства могли скопировать одно и то же одновременно. Остаётся то, что пришло раньше.
                val twin = copies[name]
                if (twin != null) extra += maxOf(twin, file.messageId)
                copies[name] = minOf(twin ?: file.messageId, file.messageId)
            }
            if (page.next == 0L) break
            from = page.next
        }
        if (!isStill(chatId, reserve, session)) return false
        if (extra.isNotEmpty()) depot.delete(reserve, extra)
        catalog.change(chatId, session) { archive -> if (archive.reserveId != reserve) archive else archive.copy(copies = copies + archive.copies.filterValues { it > newest }) }
        scanned[chatId] = reserve to moment
        show(chatId, ReserveView(missing(chatId).size))
        return true
    }

    /** Архив не запирали, и запасная группа у него та же: её могли завести заново на другом устройстве. */
    private fun isStill(chatId: Long, reserve: Long, session: Int) = catalog.state.value != null && catalog.session == session && catalog.find(chatId)?.reserveId == reserve

    /** Копирует в запасную группу то, чего там ещё нет. Правда, если с некоторыми файлами решили подождать. */
    private suspend fun copy(chatId: Long, reserve: Long, session: Int): Boolean {
        while (isStill(chatId, reserve, session)) {
            val moment = now()
            val all = missing(chatId)
            val names = all.mapTo(HashSet()) { it.first }
            absent.keys.removeIf { it !in names }
            val missing = all.filter { (name, _) -> Duration.between(absent.getOrPut(name) { moment }, moment) >= GRACE }
            show(chatId, ReserveView(all.size))
            if (missing.isEmpty()) return all.isNotEmpty()
            val result = depot.copy(chatId, missing.take(PORTION).map { it.second }, reserve)
            if (isStill(chatId, reserve, session)) learn(chatId, result.files, session)
            result.error?.let { throw it }
            // Ничего не скопировалось: этих сообщений в группе уже нет. Каталог узнает об этом при сверке.
            if (result.files.isEmpty()) return false
            delay(PAUSE / haste)
        }
        return false
    }

    /** Возвращает то, что пропало из основной группы, а в запасной осталось. Правда, если скоро надо посмотреть снова. */
    private suspend fun giveBack(chatId: Long, reserve: Long, session: Int): Boolean {
        val moment = now()
        if (lost(chatId).isEmpty()) {
            noticed.remove(chatId)
            val due = tidying[chatId] ?: return false
            if (moment < due) return true
            if (synchronizer.sync(chatId, whole = true)) tidying.remove(chatId)
            return false
        }
        if (Duration.between(noticed.getOrPut(chatId) { moment }, moment) < GRACE) return true
        // Каталог мог и отстать. Прежде чем что-то возвращать, смотрим саму группу целиком.
        if (!synchronizer.sync(chatId, whole = true) || !isStill(chatId, reserve, session)) return false
        noticed.remove(chatId)
        val items = HashSet<String>()
        while (isStill(chatId, reserve, session)) {
            val lost = lost(chatId).take(PORTION)
            if (lost.isEmpty()) break
            val result = depot.copy(reserve, lost.map { it.second }, chatId)
            synchronizer.note(chatId, result.files)
            result.files.filter { !it.name.isCard }.mapTo(items) { it.name.id }
            result.error?.let { throw it }
            // Чего не вышло скопировать, того нет и в запасной группе.
            val back = result.files.mapTo(HashSet()) { it.name.toString() }
            catalog.change(chatId, session) { archive -> archive.copy(copies = archive.copies - lost.map { it.first }.filter { it !in back }.toSet()) }
            delay(PAUSE / haste)
        }
        synchronizer.readCards()
        tidying[chatId] = now().plus(GRACE).plus(GRACE)
        if (items.isNotEmpty()) restored(chatId, items.size)
        return true
    }

    /** Чего ещё нет в запасной группе, от старого к новому. */
    private fun missing(chatId: Long): List<Pair<String, Long>> =
        catalog.find(chatId)?.let { archive -> archive.files.filterKeys { it !in archive.copies && !synchronizer.isBuried(it) }.toList().sortedBy { it.second } }.orEmpty()

    private fun lost(chatId: Long): List<Pair<String, Long>> =
        catalog.find(chatId)?.let { archive -> archive.copies.filterKeys { it !in archive.files && !synchronizer.isBuried(it) }.toList().sortedBy { it.second } }.orEmpty()

    /**
     * Удаляет файлы нарочно: сначала запасные копии, потом сами файлы.
     *
     * @param names имена файлов материала.
     * @param erase удаление из основной группы.
     */
    suspend fun forget(chatId: Long, names: Set<String>, erase: suspend () -> Unit) = try {
        turn.withLock {
            val reserve = catalog.find(chatId)?.reserveId ?: 0
            if (reserve != 0L && scan(chatId, reserve, catalog.session)) {
                val copies = catalog.find(chatId)?.copies.orEmpty().filterKeys { it in names }.values
                if (copies.isNotEmpty()) depot.delete(reserve, copies)
                catalog.change(chatId) { it.copy(copies = it.copies - names) }
            }
            erase()
        }
    } finally {
        wake()
    }

    /** Запасную группу только что завели: копировать в неё можно сразу и всё. */
    suspend fun begin(chatId: Long) {
        catalog.find(chatId)?.files?.keys?.forEach { absent[it] = Instant.EPOCH }
        look(chatId)
        wake()
    }

    /** Свежий список запасной группы: он нужен, когда она становится основной. Ложь, если её больше нет. */
    suspend fun look(chatId: Long): Boolean = turn.withLock {
        scanned.remove(chatId)
        val reserve = catalog.find(chatId)?.reserveId ?: 0
        reserve != 0L && scan(chatId, reserve, catalog.session)
    }

    private fun ownerOf(reserve: Long): Archive? = catalog.all.firstOrNull { it.reserveId == reserve }

    private fun learn(chatId: Long, files: List<StoredFile>, session: Int? = null) {
        if (files.isNotEmpty()) catalog.change(chatId, session) { archive -> archive.copy(copies = archive.copies + files.associate { it.name.toString() to it.messageId }) }
    }

    private fun show(chatId: Long, view: ReserveView) = _views.update { if (it[chatId] == view) it else it + (chatId to view) }

    private companion object {
        const val PORTION = 100
        const val PAUSE = 1000L

        /** Вести о двух группах приходят вразнобой. Прежде чем возвращать, даём им догнать друг друга. */
        val GRACE: Duration = Duration.ofSeconds(10)
        val LOOK_EVERY: Duration = Duration.ofMinutes(1)
        val SCAN_EVERY: Duration = Duration.ofHours(24)
    }
}
