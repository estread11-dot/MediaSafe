package com.mediasafe.app.crypto

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/** Откуда берутся зашифрованные куски: из очереди, из кеша или прямо из Telegram. */
interface SegmentSource {
    /** Размер зашифрованного файла целиком. */
    val length: Long

    /** Кусок шифротекста. Ждёт, пока он не найдётся. */
    fun read(segment: Int): ByteArray

    /** Кусок не прошёл проверку. Правда, если он был взят из местной копии и его стоит запросить заново. */
    fun discard(segment: Int): Boolean

    fun close() = Unit
}

/** Кусок не удалось получить: нет связи или файла больше нет. Причина внутри. */
class SourceException(cause: Exception) : IOException(cause)

/**
 * Расшифровывает оригинал с любого места, не читая остального. Каждый кусок проверяется до того, как его
 * увидят плеер или просмотрщик. Если оригинал разрезан на части, они выглядят одним целым.
 */
class SealedReader(private val sources: List<SegmentSource>, key: ByteArray, private val bound: (Int) -> ByteArray) : Closeable {
    private val key = key.copyOf()
    private val starts = LongArray(sources.size)
    private val channels = arrayOfNulls<Part>(sources.size)

    @Volatile
    private var closed = false

    /** Размер открытых данных. */
    val length: Long

    /** Почему не вышло прочитать в последний раз: плеер причину не передаёт, поэтому её помнит читатель. */
    @Volatile
    var failure: IOException? = null
        private set

    init {
        var total = 0L
        sources.forEachIndexed { i, source ->
            starts[i] = total
            total += Sealed.plainLength(source.length).also { if (it < 0) throw SealBrokenException() }
        }
        length = total
    }

    private class Part(val source: SegmentChannel, val open: SeekableByteChannel)

    /** Сколько байт прочитано. Минус один, если дальше ничего нет. */
    @Synchronized
    fun read(position: Long, target: ByteArray, offset: Int, count: Int): Int {
        if (closed) throw IOException("closed")
        if (position >= length) return -1
        if (count == 0) return 0
        val part = starts.indexOfLast { it <= position }
        val inside = position - starts[part]
        val again = HashSet<Int>()
        while (true) try {
            return attempt(part, inside, target, offset, count)
        } catch (e: IOException) {
            val channel = channels[part]?.source
            channels[part] = null
            // Кусок не прошёл проверку. Если он взят из местной копии, скачиваем его заново, но только один раз.
            // Испорченным мог оказаться и заголовок, а он лежит в самом первом куске.
            val culprit = channel?.loaded ?: 0
            val hope = channel?.trouble == null && !closed && again.add(culprit) && (sources[part].discard(culprit) or (culprit != 0 && again.add(0) && sources[part].discard(0)))
            if (hope) continue
            failure = channel?.trouble ?: SealBrokenException().also { it.addSuppressed(e) }
            throw failure!!
        }
    }

    private fun attempt(part: Int, inside: Long, target: ByteArray, offset: Int, count: Int): Int {
        val channel = channels[part] ?: SegmentChannel(sources[part]).let { Part(it, Sealed.reader(it, key, bound(part))) }.also { channels[part] = it }
        channel.open.position(inside)
        val room = minOf(count.toLong(), Sealed.plainLength(sources[part].length) - inside).toInt()
        val read = channel.open.read(ByteBuffer.wrap(target, offset, room))
        if (read <= 0) throw SealBrokenException()
        return read
    }

    fun stream(): InputStream = object : InputStream() {
        private var at = 0L
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }
        override fun read(target: ByteArray, offset: Int, count: Int): Int = read(at, target, offset, count).also { if (it > 0) at += it }
        override fun available() = (length - at).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        private fun read(position: Long, target: ByteArray, offset: Int, count: Int) = this@SealedReader.read(position, target, offset, count)
    }

    /** Весь оригинал сразу. Для снимков, которые всё равно нужны целиком. */
    fun readAll(): ByteArray {
        val data = ByteArray(Math.toIntExact(length))
        var done = 0
        while (done < data.size) done += read(done.toLong(), data, done, data.size - done)
        return data
    }

    /** Сначала будим того, кто ждёт данных из сети, и только потом закрываем остальное. */
    override fun close() {
        closed = true
        sources.forEach { it.close() }
        synchronized(this) {
            channels.fill(null)
            key.fill(0)
        }
    }
}

/** Куски шифротекста как один канал: так их понимает библиотека Tink. */
private class SegmentChannel(private val source: SegmentSource) : SeekableByteChannel {
    private var at = 0L
    private var data = ByteArray(0)

    /** Кусок, который читали последним. */
    var loaded = -1
        private set

    /** Беда с источником, а не с шифром. */
    var trouble: IOException? = null
        private set

    override fun read(target: ByteBuffer): Int {
        if (at >= source.length) return -1
        val segment = (at / Sealed.SEGMENT).toInt()
        if (segment != loaded) {
            loaded = segment
            data = try {
                source.read(segment)
            } catch (e: Exception) {
                throw SourceException(e).also { trouble = it }
            }
            trouble = null
        }
        val inside = (at % Sealed.SEGMENT).toInt()
        val count = minOf(target.remaining(), data.size - inside)
        if (count <= 0) return -1
        target.put(data, inside, count)
        at += count
        return count
    }

    override fun position() = at
    override fun position(position: Long) = apply { at = position }
    override fun size() = source.length
    override fun isOpen() = true
    override fun close() = Unit
    override fun write(source: ByteBuffer) = throw UnsupportedOperationException()
    override fun truncate(size: Long) = throw UnsupportedOperationException()
}
