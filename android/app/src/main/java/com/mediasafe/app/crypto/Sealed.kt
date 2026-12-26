package com.mediasafe.app.crypto

import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/** Данные повреждены, подменены или зашифрованы другим ключом. Показывать их нельзя. */
class SealBrokenException : IOException("Данные повреждены или зашифрованы другим ключом")

/**
 * Разметка зашифрованного потока AES256_GCM_HKDF_1MB. Шифрует и открывает его сама библиотека Google Tink,
 * здесь только размеры: они нужны, чтобы брать из Telegram лишь те куски, которые сейчас смотрят.
 */
object Sealed {
    /** Кусок шифротекста вместе с меткой. */
    const val SEGMENT = 1 shl 20
    const val TAG = 16
    const val HEADER = 40
    const val FIRST_ROOM = SEGMENT - HEADER - TAG
    const val ROOM = SEGMENT - TAG

    fun segments(plain: Long): Long = if (plain <= FIRST_ROOM) 1 else 1 + (plain - FIRST_ROOM + ROOM - 1) / ROOM

    /** Размер зашифрованного потока для открытых данных такого размера. */
    fun sealedLength(plain: Long): Long = HEADER + plain + TAG * segments(plain)

    /** Размер открытых данных. Отрицательный, если такого потока быть не может. */
    fun plainLength(sealed: Long): Long = sealed - HEADER - TAG * maxOf(1, (sealed + SEGMENT - 1) / SEGMENT)

    fun cipher(key: ByteArray) = AesGcmHkdfStreaming(key, "HmacSha256", 32, SEGMENT, 0)

    /** Шифрует данные по мере записи. Поток закончен, только когда закрыт. */
    fun sealer(output: OutputStream, key: ByteArray, bound: ByteArray): OutputStream = cipher(key).newEncryptingStream(output, bound)

    /** Шифрует небольшие данные целиком в памяти. */
    fun seal(data: ByteArray, key: ByteArray, bound: ByteArray): ByteArray {
        val output = ByteArrayOutputStream(sealedLength(data.size.toLong()).toInt())
        sealer(output, key, bound).use { it.write(data) }
        return output.toByteArray()
    }

    /** Открывает небольшие данные целиком в памяти. */
    fun open(data: ByteArray, key: ByteArray, bound: ByteArray): ByteArray {
        val plain = plainLength(data.size.toLong())
        if (data.size < HEADER + TAG || data[0].toInt() != HEADER || plain < 0) throw SealBrokenException()
        return try {
            val result = ByteBuffer.allocate(plain.toInt())
            reader(BytesChannel(data), key, bound).use { while (result.hasRemaining()) if (it.read(result) < 0) throw SealBrokenException() }
            result.array()
        } catch (e: IOException) {
            throw e as? SealBrokenException ?: SealBrokenException()
        }
    }

    /** Поток с перемоткой: Tink открывает и проверяет только те куски, которые читают. */
    fun reader(source: SeekableByteChannel, key: ByteArray, bound: ByteArray): SeekableByteChannel = cipher(key).newSeekableDecryptingChannel(source, bound)
}

/** Байты в памяти как канал с перемоткой. */
class BytesChannel(private val data: ByteArray) : SeekableByteChannel {
    private var at = 0L

    override fun read(target: ByteBuffer): Int {
        if (at >= data.size) return -1
        val count = minOf(target.remaining().toLong(), data.size - at).toInt()
        target.put(data, at.toInt(), count)
        at += count
        return count
    }

    override fun position() = at
    override fun position(position: Long) = apply { at = position }
    override fun size() = data.size.toLong()
    override fun isOpen() = true
    override fun close() = Unit
    override fun write(source: ByteBuffer) = throw UnsupportedOperationException()
    override fun truncate(size: Long) = throw UnsupportedOperationException()
}
