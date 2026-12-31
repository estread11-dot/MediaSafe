package com.mediasafe.app.work

import com.mediasafe.app.crypto.OpenReader
import com.mediasafe.app.crypto.Reader
import com.mediasafe.app.crypto.SealBrokenException
import com.mediasafe.app.crypto.SourceException
import com.mediasafe.app.storage.ArchiveLock
import com.mediasafe.app.storage.DeviceCipher
import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.storage.LockState
import com.mediasafe.app.storage.SafeFile
import com.mediasafe.app.storage.VaultSilentException
import com.mediasafe.app.telegram.TdError
import com.mediasafe.app.vault.Catalog
import com.mediasafe.app.vault.DocName
import com.mediasafe.app.vault.ItemCard
import com.mediasafe.app.vault.ItemType
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Видео, которому доверяют: оно лежит в приложении обычным файлом или вот-вот там окажется.
 *
 * @param mobile его можно скачивать и по мобильной сети: о нём просили, когда другой не было, или разрешили потом.
 */
@Serializable
data class TrustedVideo(val chatId: Long, val id: String, val size: Long, val ready: Boolean = false, val mobile: Boolean = false)

/** Очередь ждёт Wi-Fi: по мобильной сети скачивать не разрешали. */
class WaitsWifiException : IOException("Wi-Fi")

/** @param kept номера тех, про которые уже спросили, и пользователь решил оставить. */
@Serializable
private data class TrustedBook(val videos: List<TrustedVideo> = emptyList(), val kept: Set<String> = emptySet())

/**
 * Чем занята очередь.
 *
 * @param id какое видео скачивается сейчас. Пусто, если никакое.
 * @param left сколько ещё не готово вместе с ним.
 * @param trouble почему дело встало.
 */
data class TrustView(val id: String = "", val fraction: Float = 0f, val left: Int = 0, val trouble: Exception? = null)

/**
 * Открытые видео: те, которым пользователь сказал доверять. Они лежат во внутренней папке приложения без шифрования, и
 * плеер берёт их оттуда. В галерее и файловых менеджерах их не видно.
 *
 * Очередь идёт и тогда, когда архив уже заперся сам: пропуск к выбранным видео она берёт заранее, как музыка. Если же архив
 * заперли нарочно, она ждёт, пока его откроют. По мобильной сети она сама ничего не качает.
 */
class Trusted(
    private val folder: File, private val file: File, private val cipher: DeviceCipher, private val lock: ArchiveLock, private val catalog: Catalog, private val originals: Originals, private val cache: Cache,
) {
    /** Список есть, но прочитать его не вышло: защищённое хранилище телефона промолчало. Стирать и записывать пока ничего нельзя. */
    private var unread = false
    private var book = load()
    private val _state = MutableStateFlow(book.videos.associateBy { it.id })
    private val _view = MutableStateFlow(TrustView())
    private val bell = Channel<Unit>(Channel.CONFLATED)

    /** Что пишется прямо сейчас, как это остановить и чего дождаться, прежде чем стирать. */
    private class Turn(val id: String, val job: Job, val done: CompletableDeferred<Unit>)

    private var turn: Turn? = null
    private var pass: Originals.Pass? = null
    private val cards = HashMap<String, ItemCard>()

    /** Видео по номеру материала. */
    val state: StateFlow<Map<String, TrustedVideo>> = _state.asStateFlow()
    val view: StateFlow<TrustView> = _view.asStateFlow()

    /** Для проверок: сколько места на телефоне. */
    var freeSpace: () -> Long = { (generateSequence(folder) { it.parentFile }.firstOrNull { it.exists() } ?: folder).usableSpace }

    /** За сеть сейчас платят по объёму, и качать по ней без спроса нельзя. */
    var isCostly: () -> Boolean = { false }

    init {
        tidy()
    }

    /** Убирает файлы, о которых список не знает: программа исчезла между записью и пометкой. Чьи они, уже не понять. */
    private fun tidy() {
        if (unread) return
        val known = book.videos.map { it.id }.toSet()
        folder.listFiles()?.filter { it.name.substringBefore('.') !in known }?.forEach { it.delete() }
        look()
    }

    /** Читает список, если он не прочитался при запуске. */
    @Synchronized
    private fun reread() {
        if (!unread) return
        val old = load()
        if (unread) return
        val fresh = book.videos.filter { video -> old.videos.none { it.id == video.id } }
        save(old.copy(videos = old.videos + fresh))
        tidy()
    }

    private fun placeOf(id: String) = File(folder, "$id.open")
    private fun partOf(id: String) = File(folder, "$id.part")

    /** Сколько видео лежит открытыми и сколько они занимают. Начатые тоже в счёт: их кусок уже на диске. */
    fun onDisk(): Pair<Int, Long> = state.value.values.map { if (it.ready) it.size else partOf(it.id).length() }.filter { it > 0 }.let { it.size to it.sum() }

    /** Есть открытые видео, о которых ещё не спрашивали: приложение закрыли раньше, чем пользователь решил, что с ними делать. */
    val isLeft: Boolean get() = synchronized(this) { book.videos.any { it.ready && it.id !in book.kept } }

    /** О них спросили, и пользователь решил оставить. */
    @Synchronized
    fun keep() = save(book.copy(kept = book.videos.map { it.id }.toSet()))

    /** Открытый файл для плеера. Null, если его нет или он не дописан. */
    fun open(item: ItemCard): Reader? {
        if (state.value[item.id]?.ready != true) return null
        return try {
            OpenReader(placeOf(item.id)).takeIf { it.length == item.size }
        } catch (_: IOException) {
            look()
            null
        }
    }

    /** Замечает файлы, которых больше нет: очистку памяти приложения Android делает без спроса. */
    @Synchronized
    private fun look() {
        val left = book.videos.filter { !it.ready || placeOf(it.id).exists() }
        if (left.size != book.videos.size) save(book.copy(videos = left))
    }

    /** Сколько места не хватает, чтобы открыть эти видео. Ноль, если хватает. */
    fun lacking(items: Collection<ItemCard>): Long = lacking(items.sumOf { it.size }, items.maxOfOrNull { minOf(it.size, it.part) } ?: 0)

    /** @param passing пока часть видео скачивается, её зашифрованная копия лежит рядом. */
    private fun lacking(bytes: Long, passing: Long) = (bytes + passing + SPARE - freeSpace()).coerceAtLeast(0)

    /** Ставит видео в очередь: каждое скачается целиком и ляжет обычным файлом. */
    fun trust(chatId: Long, items: List<ItemCard>) {
        reread()
        // Просят прямо сейчас, в мобильной сети: значит, по ней и скачивать.
        val mobile = isCostly()
        synchronized(this) {
            val added = items.filter { it.type == ItemType.VIDEO && book.videos.none { known -> known.id == it.id } }.map { TrustedVideo(chatId, it.id, it.size, mobile = mobile) }
            if (added.isNotEmpty()) save(book.copy(videos = book.videos + added))
        }
        retry()
    }

    /** Не ждать Wi-Fi: всё, что в очереди, скачается по той сети, которая есть. */
    fun goMobile() {
        synchronized(this) { save(book.copy(videos = book.videos.map { it.copy(mobile = true) })) }
        retry()
    }

    private fun waits(video: TrustedVideo) = !video.mobile && isCostly()

    /** Перестаёт доверять: файлы стираются, очередь сокращается. */
    suspend fun forget(which: (TrustedVideo) -> Boolean) {
        reread()
        val (victims, writing) = synchronized(this) {
            val victims = book.videos.filter(which)
            if (victims.isEmpty()) return
            // Из списка они выходят сразу: иначе очередь взялась бы за них, пока мы ждём.
            save(book.copy(videos = book.videos - victims.toSet()))
            victims to turn?.takeIf { now -> victims.any { it.id == now.id } }
        }
        writing?.job?.cancel()
        // Недописанный файл сотрётся, только когда его отпустят.
        writing?.done?.await()
        withContext(Dispatchers.IO) {
            for (video in victims) {
                placeOf(video.id).delete()
                partOf(video.id).delete()
            }
        }
        bell.trySend(Unit)
    }

    /** Стирает всё открытое, даже если список так и не прочитался: кроме открытых видео, в этой папке ничего не бывает. */
    suspend fun forgetAll() {
        forget { true }
        withContext(Dispatchers.IO) {
            synchronized(this@Trusted) {
                if (!unread) return@withContext
                folder.listFiles()?.forEach { it.delete() }
                unread = false
                save(book)
            }
        }
    }

    /** Попробовать снова: появилась связь или освободилось место. */
    fun retry() {
        _view.value = _view.value.copy(trouble = null)
        bell.trySend(Unit)
    }

    /** Архив открыли или сменилась сеть: очереди пора проверить, не пора ли продолжать. */
    fun wake() {
        reread()
        bell.trySend(Unit)
    }

    /** Группа переехала в запасную. */
    @Synchronized
    fun move(from: Long, to: Long) {
        if (book.videos.any { it.chatId == from }) save(book.copy(videos = book.videos.map { if (it.chatId == from) it.copy(chatId = to) else it }))
    }

    /** Архив заперли нарочно. Ключа от видео в памяти остаться не должно, а очередь подождёт. */
    fun hold() {
        val now = synchronized(this) {
            pass?.close()
            pass = null
            cards.clear()
            turn
        }
        now?.job?.cancel()
    }

    /** Открывает видео по одному, пока очередь не опустеет. */
    suspend fun run() {
        // С какими в этот раз не вышло. Очередь вернётся к ним, когда попробует остальные.
        val later = HashSet<String>()
        val wifi = WaitsWifiException()
        var last = TrustView()
        var failed = 0
        while (true) {
            val next = next(later)
            if (next != null && waits(next.first)) {
                _view.value = TrustView(next.first.id, 0f, left(), wifi)
                ring(PAUSE)
            } else if (next != null) {
                if (fetch(next.first, next.second)) continue
                last = _view.value
                if (last.trouble is WaitsWifiException) continue
                later += next.first.id
                // Если не вышло с тремя подряд, дело, скорее всего, не в них.
                if (++failed % 3 == 0 && ring(PAUSE)) later.clear()
            } else {
                val stuck = synchronized(this) { book.videos.any { !it.ready && it.id in later && it.id in cards } }
                if (stuck) _view.value = last.copy(left = left()) else {
                    _view.value = TrustView()
                    synchronized(this) {
                        pass?.close()
                        pass = null
                        cards.clear()
                    }
                }
                ring(if (stuck) PAUSE else REST)
                later.clear()
                failed = 0
            }
        }
    }

    /** Ждёт звонка, но не дольше. Правда, если позвонили. */
    private suspend fun ring(patience: Long) = withTimeoutOrNull(patience) { bell.receive() } != null

    private fun left() = state.value.values.count { !it.ready }

    /** Очередное видео и его описание. Пока архив открыт, пропуск берётся сразу ко всей очереди. */
    private fun next(later: Set<String>): Pair<TrustedVideo, ItemCard>? {
        // Те, что ждут Wi-Fi, пропускают вперёд остальных.
        val wanted = synchronized(this) { book.videos.filter { !it.ready } }.sortedBy(::waits)
        if (wanted.isEmpty()) return null
        if (lock.state.value == LockState.OPEN && wanted.any { it.id !in cards }) {
            val found = wanted.mapNotNull { video -> catalog.find(video.chatId)?.items?.get(video.id)?.card?.let { video to it } }
            if (found.isNotEmpty()) try {
                val fresh = originals.pass(found.map { (video, card) -> video.chatId to card })
                synchronized(this) {
                    // Пока брали пропуск, архив могли запереть нарочно. Оставлять ключ в памяти тогда нельзя.
                    if (lock.state.value != LockState.OPEN) fresh.close() else {
                        pass?.close()
                        pass = fresh
                        found.forEach { (video, card) -> cards[video.id] = card }
                    }
                }
            } catch (_: IOException) {
                // Архив заперли в ту же секунду.
            }
        }
        return synchronized(this) { wanted.firstNotNullOfOrNull { video -> cards[video.id]?.takeIf { video.id !in later }?.let { video to it } } }
    }

    /** @return ложь, если сейчас продолжать бесполезно и надо подождать. */
    private suspend fun fetch(video: TrustedVideo, card: ItemCard): Boolean {
        val done = CompletableDeferred<Unit>()
        try {
            coroutineScope {
                val job = launch(Dispatchers.IO, CoroutineStart.LAZY) { write(video, card) }
                val source = synchronized(this@Trusted) {
                    // Ему могли как раз перестать доверять, а архив запереть.
                    if (book.videos.none { it.id == video.id } || pass == null) null else Turn(video.id, job, done).also { turn = it }
                }
                if (source == null) job.cancel() else job.join()
            }
            return trouble == null
        } catch (e: CancellationException) {
            throw e
        } finally {
            synchronized(this) { turn = null }
            done.complete(Unit)
        }
    }

    private val trouble get() = _view.value.trouble

    private suspend fun write(video: TrustedVideo, card: ItemCard) {
        fun show(fraction: Float, trouble: Exception? = null) {
            _view.value = TrustView(video.id, fraction, left(), trouble)
        }
        val part = partOf(video.id)
        try {
            if (lacking(card.size - part.length(), minOf(card.size, card.part)) > 0) throw NoRoomException()
            show(0f)
            folder.mkdirs()
            val reader = synchronized(this) { (pass ?: return).open(video.chatId, card, passing = true) }
            val buffer = ByteArray(1 shl 18)
            coroutineScope {
                // Чтение из сети само отмены не замечает. Его будит закрытый читатель.
                val watch = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        reader.close()
                    }
                }
                try {
                    RandomAccessFile(part, "rw").use { target ->
                        // Если телефон выключился внезапно, конец файла мог не записаться. Но всё до последнего полного шага точно на
                        // месте: следующий начинается только после сброса.
                        var at = if (target.length() > card.size) 0 else (target.length() - 1).coerceAtLeast(0) / STEP * STEP
                        target.setLength(at)
                        target.seek(at)
                        while (at < card.size) {
                            // Из дома могли выйти, и Wi-Fi остался там.
                            if (at % STEP == 0L && waits(state.value[video.id] ?: video)) throw WaitsWifiException()
                            val read = reader.read(at, buffer, 0, minOf(buffer.size.toLong(), STEP - at % STEP).toInt())
                            if (read <= 0) throw SealBrokenException()
                            target.write(buffer, 0, read)
                            at += read
                            if (at % STEP == 0L) target.fd.sync()
                            show(at.toFloat() / card.size)
                        }
                        target.fd.sync()
                    }
                } finally {
                    buffer.fill(0)
                    watch.cancel()
                }
            }
            if (!part.renameTo(placeOf(video.id))) throw IOException("Файл не переименовался")
            synchronized(this) { save(book.copy(videos = book.videos.map { if (it.id == video.id) it.copy(ready = true, size = card.size) else it })) }
            // Зашифрованные копии того же самого больше не нужны.
            for (number in 0 until card.parts) cache.forget(DocName.data(card.id, number))
        } catch (e: IOException) {
            if (!currentCoroutineContext().job.isActive) throw CancellationException()
            // Архив заперли нарочно: это не беда, очередь продолжит, когда его откроют.
            if (synchronized(this) { pass == null }) return
            val gone = e is SealBrokenException || ((e as? SourceException)?.cause as? TdError)?.code == 404
            if (gone) {
                // Открыть его нельзя, и остальным оно мешать не должно.
                ErrorLog.write("Открытое видео", e)
                synchronized(this) { save(book.copy(videos = book.videos.filter { it.id != video.id })) }
                part.delete()
            } else show(_view.value.fraction, e)
        }
    }

    private fun load(): TrustedBook = try {
        unread = false
        SafeFile.read(file)?.let(cipher::unprotect)?.let { Json.decodeFromString<TrustedBook>(String(it)) }
    } catch (e: VaultSilentException) {
        ErrorLog.write("Список открытых видео", e)
        unread = true
        null
    } catch (e: Exception) {
        if (e !is IOException && e !is IllegalArgumentException) throw e
        ErrorLog.write("Список открытых видео", e)
        null
    } ?: TrustedBook()

    /** Запоминает и записывает список. Пустой не хранится вовсе. */
    @Synchronized
    private fun save(next: TrustedBook) {
        book = next
        _state.value = next.videos.associateBy { it.id }
        if (unread) return
        try {
            if (next.videos.isEmpty()) file.delete() else SafeFile.write(file, cipher.protect(Json.encodeToString(next).toByteArray()))
        } catch (e: IOException) {
            ErrorLog.write("Список открытых видео", e)
        }
    }

    private companion object {
        /** Столько места на телефоне должно остаться после всего. */
        const val SPARE = 512L shl 20
        const val PAUSE = 20_000L
        const val REST = 5 * 60_000L

        /** Через столько написанного файл сбрасывается в память телефона по-настоящему. */
        const val STEP = 8L shl 20
    }
}
