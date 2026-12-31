package com.mediasafe.app.work

import com.mediasafe.app.crypto.KeyPurpose
import com.mediasafe.app.crypto.SealedReader
import com.mediasafe.app.crypto.Sealed
import com.mediasafe.app.crypto.SegmentSource
import com.mediasafe.app.storage.ArchiveLock
import com.mediasafe.app.telegram.Depot
import com.mediasafe.app.telegram.TdError
import com.mediasafe.app.vault.Catalog
import com.mediasafe.app.vault.DocName
import com.mediasafe.app.vault.ItemCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap

/**
 * Открывает оригиналы для просмотрщика и плеера. Нужные куски берутся из очереди отправки, потом из кеша,
 * потом из Telegram, а расшифровываются только в памяти.
 */
class Originals(private val lock: ArchiveLock, private val catalog: Catalog, private val outbox: Outbox, private val cache: Cache, private val depot: Depot, private val scope: CoroutineScope) {

    /** Читатель с любого места. Закрыть его обязан тот, кто открыл. */
    fun open(chatId: Long, item: ItemCard): SealedReader = pass(emptyList()).use { it.open(chatId, item) }

    /**
     * Заранее скачивает оригинал в кеш, зашифрованным. Сначала начало и самый конец: с них плеер и начинает, поэтому
     * видео заиграет сразу, даже если остальное ещё не готово.
     *
     * @param most больше стольких кусков не брать.
     * @param calm дождаться, пока то, что смотрят сейчас, перестанет нуждаться в сети.
     */
    suspend fun warm(chatId: Long, item: ItemCard, most: Int, calm: suspend () -> Unit) {
        var room = most
        for ((name, length) in partsOf(item) { name, length -> name to length }) {
            if (room <= 0) return
            if (outbox.find(name) != null) continue
            val count = ((length + Sealed.SEGMENT - 1) / Sealed.SEGMENT).toInt()
            val order = ((0 until minOf(START, count)) + (count - 1) + (0 until count)).distinct().filter { !cache.hasPart(name, it) }.take(room)
            room -= order.size
            if (order.isEmpty()) continue
            val message = catalog.find(chatId)?.files?.get(name.toString()) ?: return
            depot.hold(chatId, message)
            try {
                for (segment in order) {
                    calm()
                    // Плеер мог взять этот кусок сам.
                    if (cache.hasPart(name, segment)) continue
                    val start = segment.toLong() * Sealed.SEGMENT
                    cache.write(name, depot.read(chatId, message, start, minOf(Sealed.SEGMENT.toLong(), length - start).toInt(), quiet = true), segment)
                }
            } finally {
                scope.launch { depot.release(chatId, message) }
            }
        }
    }

    /**
     * Пропуск к нескольким материалам. С ним они открываются и тогда, когда архив уже заперт: так играет музыка,
     * пока телефон лежит в кармане. Закрыть его обязан тот, кто взял: вместе с ним забывается и ключ.
     */
    fun pass(items: List<Pair<Long, ItemCard>>): Pass {
        val key = lock.lease() ?: throw IOException("Архив заперт")
        val content = key.of(KeyPurpose.CONTENT)
        key.erase()
        val files = items.map { it.first }.distinct().associateWith { catalog.find(it)?.files.orEmpty() }
        return Pass(content, items.flatMap { (chatId, item) -> (0 until item.parts).map { DocName.data(item.id, it).toString() }.mapNotNull { name -> files.getValue(chatId)[name]?.let { name to it } } }.toMap())
    }

    inner class Pass internal constructor(private val content: ByteArray, private val messages: Map<String, Long>) : Closeable {
        /** @param passing читают один раз подряд, и в кеше этому делать нечего. */
        fun open(chatId: Long, item: ItemCard, passing: Boolean = false): SealedReader {
            val sources = partsOf(item) { name, length -> Part(chatId, name, length, outbox.find(name), messages[name.toString()], passing) }
            return SealedReader(sources, content) { part -> DocName.data(item.id, part).bound(item.parts) }
        }

        override fun close() = content.fill(0)
    }

    private fun <T> partsOf(item: ItemCard, make: (DocName, Long) -> T): List<T> = (0 until item.parts).map { part ->
        make(DocName.data(item.id, part), Sealed.sealedLength(if (part < item.parts - 1) item.part else item.size - item.part * (item.parts - 1)))
    }

    /** Лежит ли оригинал на этом телефоне целиком: скачивать для просмотра ничего не придётся. */
    fun isHere(item: ItemCard): Boolean = partsOf(item) { name, length -> outbox.find(name) != null || cache.has(name, length) }.all { it }

    private inner class Part(private val chatId: Long, private val name: DocName, override val length: Long, private val waiting: File?, private val known: Long?, private val passing: Boolean) : SegmentSource {
        private val work = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.IO)

        /** Скачивает кто-то один: либо то, что нужно сейчас, либо запас на будущее. */
        private val line = Mutex()

        @Volatile
        private var wanted = 0

        @Volatile
        private var message = 0L

        /** Запас, который не попадёт в кеш. Отсюда его и заберут. */
        private val spare = ConcurrentHashMap<Int, ByteArray>()

        override fun read(segment: Int): ByteArray {
            wanted = segment
            local(segment)?.let { ready -> return ready.also { prepare(segment + 1) } }
            val data = try {
                runBlocking { work.async { fetch(segment, false) }.await() }
            } catch (e: CancellationException) {
                throw IOException("closed", e)
            }
            // Первый кусок читают дважды: сначала ради заголовка, потом целиком. Кеша, который бы его придержал, здесь нет.
            if (passing && segment == 0) spare[0] = data
            prepare(segment + 1)
            return data
        }

        private fun local(segment: Int): ByteArray? {
            if (waiting != null && waiting.exists()) try {
                RandomAccessFile(waiting, "r").use { file ->
                    file.seek(segment.toLong() * Sealed.SEGMENT)
                    return ByteArray(sizeOf(segment)).also(file::readFully)
                }
            } catch (_: IOException) {
                // Файл только что отправили, и он уже переехал в кеш.
            }
            return spare.remove(segment) ?: cache.read(name, segment)
        }

        private fun sizeOf(segment: Int) = minOf(Sealed.SEGMENT.toLong(), length - segment.toLong() * Sealed.SEGMENT).toInt()

        /** @param ahead про запас. Пустой ответ значит, что такой кусок уже есть или больше не нужен. */
        private suspend fun fetch(segment: Int, ahead: Boolean): ByteArray = line.withLock {
            // Забирать из запаса, когда запасаем сами, нельзя: он для того, кто читает.
            if (ahead) { if (segment <= wanted || spare.containsKey(segment) || cache.hasPart(name, segment)) return EMPTY } else local(segment)?.let { return it }
            if (message == 0L) message = (catalog.find(chatId)?.files?.get(name.toString()) ?: known ?: throw TdError(404, "Not Found")).also { depot.hold(chatId, it) }
            val data = depot.read(chatId, message, segment.toLong() * Sealed.SEGMENT, sizeOf(segment))
            if (!passing) cache.write(name, data, segment) else if (ahead) spare[segment] = data
            // Прочитали до конца, и копия, которую держит библиотека, больше не нужна: у большого видео таких частей несколько.
            if (passing && segment.toLong() * Sealed.SEGMENT + data.size == length) letGo()
            return data
        }

        private fun letGo() {
            val used = synchronized(spare) { message.also { message = 0 } }
            if (used != 0L) scope.launch { depot.release(chatId, used) }
        }

        /** Тихо скачивает несколько следующих кусков, если сейчас никто ничего не ждёт. */
        private fun prepare(first: Int) {
            if (waiting != null || line.isLocked) return
            work.launch {
                try {
                    var next = first
                    while (next in wanted..wanted + AHEAD && next.toLong() * Sealed.SEGMENT < length) {
                        fetch(next, true)
                        next++
                    }
                } catch (_: TdError) {
                    // Понадобится кусок — плеер попросит его сам.
                }
            }
        }

        override fun discard(segment: Int) = cache.discard(name, segment)

        override fun close() {
            work.cancel()
            spare.clear()
            letGo()
        }
    }

    companion object {
        /** Столько кусков в начале нужно, чтобы видео пошло без запинки. */
        const val START = 4
        private val EMPTY = ByteArray(0)

        /** Столько кусков готовится заранее, чтобы видео не спотыкалось. */
        private const val AHEAD = 3
    }
}
