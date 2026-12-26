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

/**
 * Открывает оригиналы для просмотрщика и плеера. Нужные куски берутся из очереди отправки, потом из кеша,
 * потом из Telegram, а расшифровываются только в памяти.
 */
class Originals(private val lock: ArchiveLock, private val catalog: Catalog, private val outbox: Outbox, private val cache: Cache, private val depot: Depot, private val scope: CoroutineScope) {

    /** Читатель с любого места. Закрыть его обязан тот, кто открыл. */
    fun open(chatId: Long, item: ItemCard): SealedReader = pass(emptyList()).use { it.open(chatId, item) }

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
        fun open(chatId: Long, item: ItemCard): SealedReader {
            val sources = partsOf(item) { name, length -> Part(chatId, name, length, outbox.find(name), messages[name.toString()]) }
            return SealedReader(sources, content) { part -> DocName.data(item.id, part).bound(item.parts) }
        }

        override fun close() = content.fill(0)
    }

    private fun <T> partsOf(item: ItemCard, make: (DocName, Long) -> T): List<T> = (0 until item.parts).map { part ->
        make(DocName.data(item.id, part), Sealed.sealedLength(if (part < item.parts - 1) item.part else item.size - item.part * (item.parts - 1)))
    }

    /** Лежит ли оригинал на этом телефоне целиком: скачивать для просмотра ничего не придётся. */
    fun isHere(item: ItemCard): Boolean = partsOf(item) { name, length -> outbox.find(name) != null || cache.has(name, length) }.all { it }

    private inner class Part(private val chatId: Long, private val name: DocName, override val length: Long, private val waiting: File?, private val known: Long?) : SegmentSource {
        private val work = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.IO)

        /** Скачивает кто-то один: либо то, что нужно сейчас, либо запас на будущее. */
        private val line = Mutex()

        @Volatile
        private var wanted = 0
        private var message = 0L

        override fun read(segment: Int): ByteArray {
            wanted = segment
            local(segment)?.let { ready -> return ready.also { prepare(segment + 1) } }
            val data = try {
                runBlocking { work.async { fetch(segment) }.await() }
            } catch (e: CancellationException) {
                throw IOException("closed", e)
            }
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
            return cache.read(name, segment)
        }

        private fun sizeOf(segment: Int) = minOf(Sealed.SEGMENT.toLong(), length - segment.toLong() * Sealed.SEGMENT).toInt()

        private suspend fun fetch(segment: Int): ByteArray = line.withLock {
            cache.read(name, segment)?.let { return it }
            if (message == 0L) message = (catalog.find(chatId)?.files?.get(name.toString()) ?: known ?: throw TdError(404, "Not Found")).also { depot.hold(chatId, it) }
            depot.read(chatId, message, segment.toLong() * Sealed.SEGMENT, sizeOf(segment)).also { cache.write(name, it, segment) }
        }

        /** Тихо скачивает несколько следующих кусков, если сейчас никто ничего не ждёт. */
        private fun prepare(first: Int) {
            if (waiting != null || line.isLocked) return
            work.launch {
                try {
                    var next = first
                    while (next in wanted..wanted + AHEAD && next.toLong() * Sealed.SEGMENT < length) {
                        if (cache.read(name, next) == null) fetch(next)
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
            val used = message
            if (used != 0L) scope.launch { depot.release(chatId, used) }
        }
    }

    private companion object {
        /** Столько кусков готовится заранее, чтобы видео не спотыкалось. */
        const val AHEAD = 3
    }
}
