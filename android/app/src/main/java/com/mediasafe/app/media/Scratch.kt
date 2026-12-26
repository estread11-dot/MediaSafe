package com.mediasafe.app.media

import android.media.MediaDataSource
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import com.mediasafe.app.storage.ErrorLog
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Зашифрованный черновик, в который камера пишет видео. Камере он кажется обычным файлом: писать можно в любое
 * место и возвращаться назад, как того требует формат MP4. На деле каждый блок уходит в память телефона уже
 * зашифрованным. Ключ у каждого черновика свой, случайный.
 */
class Scratch private constructor(val file: File, private val key: ByteArray, length: Long, fresh: Boolean) : Closeable {
    private class Block(val data: ByteArray = ByteArray(BLOCK), var dirty: Boolean = false)

    /** Чем открыть законченный черновик снова. */
    class Label(val key: ByteArray, val size: Long)

    constructor(file: File) : this(file, ByteArray(32).also(SecureRandom()::nextBytes), 0, fresh = true)
    constructor(file: File, label: Label) : this(file, label.key.copyOf(), label.size, fresh = false)

    private val storage = RandomAccessFile(file.apply { parentFile?.mkdirs() }, "rw").apply { if (fresh) setLength(0) }
    private val random = SecureRandom()

    /** Последние блоки остаются открытыми: камера пишет мелкими порциями, и каждую шифровать заново незачем. */
    private val recent = object : LinkedHashMap<Long, Block>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Long, Block>): Boolean {
            if (size <= OPEN) return false
            store(eldest.key, eldest.value)
            return true
        }
    }

    @get:Synchronized
    var size = length
        private set
    private var closed = false

    @Synchronized
    fun write(at: Long, data: ByteArray, count: Int) {
        check(!closed)
        var done = 0
        while (done < count) {
            val place = at + done
            val inside = (place % BLOCK).toInt()
            val portion = minOf(BLOCK - inside, count - done)
            val block = block(place / BLOCK)
            System.arraycopy(data, done, block.data, inside, portion)
            block.dirty = true
            done += portion
        }
        size = maxOf(size, at + count)
    }

    /** Сколько прочитано. Минус один, если дальше ничего нет. */
    @Synchronized
    fun read(at: Long, target: ByteArray, offset: Int, count: Int): Int {
        check(!closed)
        if (at >= size) return -1
        val inside = (at % BLOCK).toInt()
        val portion = minOf(minOf(BLOCK - inside, count).toLong(), size - at).toInt()
        System.arraycopy(block(at / BLOCK).data, inside, target, offset, portion)
        return portion
    }

    private fun block(number: Long): Block = recent[number] ?: load(number).also { recent[number] = it }

    private fun load(number: Long): Block {
        val block = Block()
        val sealed = ByteArray(SEALED)
        if ((number + 1) * SEALED > storage.length()) return block
        storage.seek(number * SEALED)
        storage.readFully(sealed)
        // Блок, до которого ещё не дошли, состоит из нулей.
        if (sealed.all { it == 0.toByte() }) return block
        cipher(Cipher.DECRYPT_MODE, number, sealed.copyOf(NONCE)).doFinal(sealed, NONCE, SEALED - NONCE, block.data)
        return block
    }

    private fun store(number: Long, block: Block) {
        if (!block.dirty) return
        // Блок могут переписать, поэтому nonce каждый раз новый и случайный.
        val nonce = ByteArray(NONCE).also(random::nextBytes)
        storage.seek(number * SEALED)
        storage.write(nonce + cipher(Cipher.ENCRYPT_MODE, number, nonce).doFinal(block.data))
        block.dirty = false
    }

    private fun cipher(mode: Int, number: Long, nonce: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        updateAAD(number.toString().toByteArray())
    }

    fun stream(): InputStream = object : InputStream() {
        private var at = 0L
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }
        override fun read(target: ByteArray, offset: Int, count: Int) = this@Scratch.read(at, target, offset, count).also { if (it > 0) at += it }
    }

    /** Для чтения длительности и миниатюры. Закрытие черновик не трогает. */
    fun source() = object : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int) = if (size == 0) 0 else this@Scratch.read(position, buffer, offset, size)
        override fun getSize() = this@Scratch.size
        override fun close() = Unit
    }

    /** Черновик как файл, который можно отдать камере. */
    fun descriptor(storage: StorageManager): ParcelFileDescriptor {
        val worker = HandlerThread("scratch").apply { start() }
        return storage.openProxyFileDescriptor(
            ParcelFileDescriptor.MODE_READ_WRITE,
            object : ProxyFileDescriptorCallback() {
                override fun onGetSize() = this@Scratch.size

                override fun onRead(offset: Long, size: Int, data: ByteArray): Int = guard("read") {
                    var done = 0
                    while (done < size) {
                        val read = read(offset + done, data, done, size - done)
                        if (read <= 0) break
                        done += read
                    }
                    done
                }

                override fun onWrite(offset: Long, size: Int, data: ByteArray): Int = guard("write") {
                    write(offset, data, size)
                    size
                }

                override fun onFsync() = Unit

                override fun onRelease() {
                    worker.quitSafely()
                }
            },
            Handler(worker.looper),
        )
    }

    private fun guard(name: String, work: () -> Int): Int = try {
        work()
    } catch (e: Exception) {
        ErrorLog.write("Запись видео", e)
        throw ErrnoException(name, if (e is GeneralSecurityException || e is IllegalStateException) OsConstants.EIO else OsConstants.ENOSPC)
    }

    /** Запись закончена: всё дописывается в память телефона. */
    @Synchronized
    fun finish(): Label {
        check(!closed)
        recent.forEach { (number, block) -> store(number, block) }
        storage.fd.sync()
        return Label(key.copyOf(), size)
    }

    /** Забывает всё открытое. Сам зашифрованный файл остаётся. */
    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        recent.values.forEach { it.data.fill(0) }
        recent.clear()
        key.fill(0)
        storage.close()
    }

    /** Черновик не нужен. */
    fun discard() {
        close()
        file.delete()
    }

    private companion object {
        const val BLOCK = 64 * 1024
        const val NONCE = 12
        const val SEALED = NONCE + BLOCK + 16
        const val OPEN = 8
    }
}
