package com.mediasafe.app.work

import com.mediasafe.app.crypto.Sealed
import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.storage.SafeFile
import com.mediasafe.app.vault.DocName
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Копии файлов из Telegram, чтобы не скачивать их снова. Лежат точно такими же, какими пришли, то есть
 * зашифрованными. Когда места становится больше разрешённого, первым уходит то, что дольше не открывали.
 */
class Cache(private val folder: File, private val limit: () -> Long) {
    private var size = -1L

    /** Сколько места занято. */
    @Synchronized
    fun size(): Long {
        if (size < 0) size = files().sumOf { it.length() }
        return size
    }

    /** Кусок шифротекста или null, если его здесь нет. */
    @Synchronized
    fun read(name: DocName, segment: Int): ByteArray? {
        val part = partOf(name, segment)
        if (part.exists()) return SafeFile.read(part)?.also { touch(part) }
        val whole = wholeOf(name)
        val start = segment.toLong() * Sealed.SEGMENT
        if (start >= whole.length()) return null
        return try {
            RandomAccessFile(whole, "r").use { file ->
                file.seek(start)
                ByteArray(minOf(Sealed.SEGMENT.toLong(), file.length() - start).toInt()).also(file::readFully)
            }.also { touch(whole) }
        } catch (_: IOException) {
            null
        }
    }

    /** Лежит ли здесь весь файл. [length] — размер шифротекста. */
    @Synchronized
    fun has(name: DocName, length: Long): Boolean = wholeOf(name).length() == length || (0..(length - 1) / Sealed.SEGMENT).all { partOf(name, it.toInt()).exists() }

    /** Лежит ли здесь один этот кусок. */
    @Synchronized
    fun hasPart(name: DocName, segment: Int): Boolean = partOf(name, segment).exists() || wholeOf(name).exists()

    /** Небольшой файл целиком: так хранятся карточки. */
    fun read(name: DocName): ByteArray? = read(name, 0)

    fun write(name: DocName, data: ByteArray, segment: Int = 0) {
        synchronized(this) {
            val place = partOf(name, segment)
            try {
                val before = place.length()
                SafeFile.write(place, data, durable = false)
                if (size >= 0) size += data.size - before
            } catch (e: IOException) {
                // Без кеша всё работает, просто файл скачается ещё раз.
                ErrorLog.write("Кеш", e)
                return
            }
        }
        trim()
    }

    /** Забирает к себе готовый файл: он только что отправлен, и скачивать его незачем. */
    fun adopt(name: DocName, file: File) {
        val length = file.length()
        if (length > limit() / 2) {
            file.delete()
            return
        }
        synchronized(this) {
            val place = wholeOf(name).apply { parentFile?.mkdirs() }
            if (file.renameTo(place) && size >= 0) size += length
        }
        trim()
    }

    /** Кусок оказался испорченным. Правда, если он был здесь и его стоит скачать заново. */
    @Synchronized
    fun discard(name: DocName, segment: Int): Boolean = erase(partOf(name, segment)) or erase(wholeOf(name))

    /** Убирает всё, что относится к файлу. */
    @Synchronized
    fun forget(name: DocName) {
        val start = stem(name) + "."
        wholeOf(name).parentFile?.listFiles { file -> file.name.startsWith(start) }?.forEach(::erase)
    }

    /** Очищает кеш. В Telegram при этом всё остаётся. */
    @Synchronized
    fun clear() {
        files().forEach { it.delete() }
        size = -1
    }

    /** Освобождает место, если занято больше разрешённого. Убирает с запасом, чтобы не заниматься этим после каждого куска. */
    @Synchronized
    fun trim() {
        val most = limit()
        if (size() <= most) return
        for (file in files().sortedBy { it.lastModified() }) {
            if (size <= most / 10 * 9) break
            erase(file)
        }
    }

    /** Отдаёт место: в телефоне оно понадобилось для более важного. */
    @Synchronized
    fun shrink(bytes: Long) {
        val goal = maxOf(0, size() - bytes)
        for (file in files().sortedBy { it.lastModified() }) {
            if (size <= goal) break
            erase(file)
        }
    }

    /** Отмечает, что файлом пользовались: такие уходят из кеша последними. */
    private fun touch(file: File) {
        val now = System.currentTimeMillis()
        if (now - file.lastModified() > TOUCH_EVERY) file.setLastModified(now)
    }

    private fun erase(file: File): Boolean {
        val length = file.length()
        if (!file.delete()) return false
        if (size >= 0) size -= length
        return true
    }

    private fun files(): List<File> = folder.walkBottomUp().filter { it.isFile }.toList()
    private fun stem(name: DocName) = name.toString().substringBeforeLast('.')
    private fun partOf(name: DocName, segment: Int) = File(File(folder, name.id.take(2)), "${stem(name)}.${if (name.isCard) "card" else segment}")
    private fun wholeOf(name: DocName) = File(File(folder, name.id.take(2)), "${stem(name)}.all")

    private companion object {
        const val TOUCH_EVERY = 5 * 60_000L
    }
}
