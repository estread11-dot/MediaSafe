package com.mediasafe.app.crypto

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** Открытые данные с любого места: расшифрованные по ходу дела или уже лежащие открытым файлом. */
interface Reader : Closeable {
    val length: Long

    /** Почему не вышло прочитать в последний раз: плеер причину не передаёт. */
    val failure: IOException?

    /** Сколько байт прочитано. Минус один, если дальше ничего нет. */
    fun read(position: Long, target: ByteArray, offset: Int, count: Int): Int
}

/** Видео, которому доверяют. */
class OpenReader(file: File) : Reader {
    private val source = RandomAccessFile(file, "r")
    override val length: Long = source.length()

    @Volatile
    override var failure: IOException? = null
        private set

    @Synchronized
    override fun read(position: Long, target: ByteArray, offset: Int, count: Int): Int = try {
        source.seek(position)
        source.read(target, offset, count)
    } catch (e: IOException) {
        failure = e
        throw e
    }

    override fun close() = source.close()
}
