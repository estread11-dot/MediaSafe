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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
     * поэтому сразу копируется только то, что отправило само это приложение. У каждой группы отсчёт свой.
     */
    private val absent = ConcurrentHashMap<Pair<Long, String>, Instant>()

    /** Вторые копии одного и того же: запасная группа и сообщение, а значение — имя файла. */
    private val doubles = ConcurrentHashMap<Pair<Long, Long>, String>()

    /** Когда в запасную группу в последний раз что-то копировало другое устройство. */
    private val heard = ConcurrentHashMap<Long, Instant>()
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
            ownerOf(chat)?.let {
                heard[chat] = now()
                learn(it.chatId, chat, listOf(file))
            }
            wake()
        }
        depot.onVanished { chat, messages ->
            ownerOf(chat)?.let { owner ->
                val gone = messages.toSet()
                catalog.change(owner.chatId) { archive -> archive.copy(copies = archive.copies.filterValues { it !in gone }) }
                gone.forEach { doubles -= chat to it }
            }
            wake()
        }
    }

    fun viewOf(chatId: Long): ReserveView = _views.value[chatId] ?: ReserveView()

    fun wake() {
        bell.trySend(Unit)
    }

    /** Файл отправило это приложение: он новый, и ждать с его копией нечего. */
    fun note(chatId: Long, file: StoredFile) {
        absent[chatId to file.name.toString()] = Instant.EPOCH
        wake()
    }

    /** Архив заперли: всё, что о нём помнили, забываем. */
    fun close() {
        scanned.clear()
        noticed.clear()
        tidying.clear()
        absent.clear()
        doubles.clear()
        heard.clear()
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
            clean(chatId, reserve)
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
        // Пока группу просматривали, в неё могло прийти что-то ещё.
        catalog.find(chatId)?.copies.orEmpty().forEach { (name, message) -> if (message > newest && name in copies) doubles[reserve to message] = name }
        catalog.change(chatId, session) { archive -> if (archive.reserveId != reserve) archive else archive.copy(copies = archive.copies.filterValues { it > newest } + copies) }
        scanned[chatId] = reserve to moment
        show(chatId, ReserveView(missing(chatId).size))
        return true
    }

    /** Убирает из запасной группы лишнее: вторые копии и то, что пользователь удалил. */
    private suspend fun clean(chatId: Long, reserve: Long) {
        val archive = catalog.find(chatId)?.takeIf { it.reserveId == reserve } ?: return
        val dead = archive.copies.filterKeys(synchronizer::isBuried)
        val extra = doubles.keys.filter { it.first == reserve }.map { it.second }
        if (dead.isEmpty() && extra.isEmpty()) return
        depot.delete(reserve, dead.values + extra)
        catalog.change(chatId) { known -> if (known.reserveId != reserve) known else known.copy(copies = known.copies - dead.keys) }
        extra.forEach { doubles -= reserve to it }
    }

    /** Между порциями пускаем вперёд того, кто хочет что-то удалить: копирование может идти долго. */
    private suspend fun breathe() {
        turn.unlock()
        try {
            delay(PAUSE / haste)
        } finally {
            withContext(NonCancellable) { turn.lock() }
        }
    }

    /** Архив не запирали, и запасная группа у него та же: её могли завести заново на другом устройстве. */
    private fun isStill(chatId: Long, reserve: Long, session: Int) = catalog.state.value != null && catalog.session == session && catalog.find(chatId)?.reserveId == reserve

    /** Копирует в запасную группу то, чего там ещё нет. Правда, если с некоторыми файлами решили подождать. */
    private suspend fun copy(chatId: Long, reserve: Long, session: Int): Boolean {
        while (isStill(chatId, reserve, session)) {
            val moment = now()
            val all = missing(chatId)
            val names = all.mapTo(HashSet()) { it.first }
            absent.keys.removeIf { (chat, name) -> chat == chatId && name !in names }
            // Пока копирует другое устройство, не мешаем: иначе у каждого файла было бы по две копии. Своё копируем всегда.
            val isOther = Duration.between(heard[reserve] ?: Instant.EPOCH, moment) < GRACE
            val missing = all.filter { (name, _) -> absent.getOrPut(chatId to name) { moment }.let { since -> since == Instant.EPOCH || !isOther && Duration.between(since, moment) >= GRACE } }
            show(chatId, ReserveView(all.size))
            if (missing.isEmpty()) return all.isNotEmpty()
            val result = depot.copy(chatId, missing.take(PORTION).map { it.second }, reserve)
            learn(chatId, reserve, result.files)
            // Чем кончилось, неизвестно: копия могла и дойти. Прежде чем делать вторую, посмотрим в самой группе.
            if (result.error?.code == 0) scanned.remove(chatId)
            result.error?.let { throw it }
            // Ничего не скопировалось: этих сообщений в группе уже нет. Каталог узнает об этом при сверке.
            if (result.files.isEmpty()) return false
            breathe()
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
            breathe()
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
     * @throws TdError до запасной копии не добраться. Тогда не удаляется ничего: иначе удалённое потом вернулось бы.
     */
    suspend fun forget(chatId: Long, names: Set<String>, erase: suspend () -> Unit) = try {
        turn.withLock {
            // Пока ждали своей очереди, архив могли запереть.
            val archive = catalog.find(chatId) ?: throw TdError(0, "Архив заперт")
            val reserve = archive.reserveId
            if (reserve != 0L) {
                val known = if (scan(chatId, reserve, catalog.session)) catalog.find(chatId) else null
                if (known != null) {
                    val copies = known.copies.filterKeys { it in names }.values + doubles.filter { (place, name) -> place.first == reserve && name in names }.keys.map { it.second }
                    if (copies.isNotEmpty()) depot.delete(reserve, copies)
                    catalog.change(chatId) { it.copy(copies = it.copies - names) }
                } else if (!viewOf(chatId).isLost) {
                    // Если запасной группы больше нет, стирать в ней нечего. А эта просто не прочиталась.
                    throw TdError(0, "Запасная группа не прочиталась")
                }
            }
            erase()
        }
    } finally {
        wake()
    }

    /** Запасную группу только что завели: копировать в неё можно сразу и всё. */
    suspend fun begin(chatId: Long) {
        catalog.find(chatId)?.files?.keys?.forEach { absent[chatId to it] = Instant.EPOCH }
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

    /** Запоминает, что появилось в запасной группе. */
    private fun learn(chatId: Long, reserve: Long, files: List<StoredFile>) {
        val known = catalog.find(chatId)?.takeIf { it.reserveId == reserve && files.isNotEmpty() }?.copies ?: return
        // Два устройства скопировали одно и то же. Остаётся то, что пришло раньше, а вторую копию надо убрать.
        for (file in files) known[file.name.toString()]?.takeIf { it != file.messageId }?.let { twin -> doubles[reserve to maxOf(twin, file.messageId)] = file.name.toString() }
        catalog.change(chatId) { archive ->
            if (archive.reserveId != reserve) archive else archive.copy(copies = archive.copies + files.associate { file -> file.name.toString().let { it to minOf(archive.copies[it] ?: file.messageId, file.messageId) } })
        }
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
