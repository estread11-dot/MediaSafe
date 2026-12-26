package com.mediasafe.app.work

import com.mediasafe.app.crypto.ArchiveKey
import com.mediasafe.app.crypto.KeyPurpose
import com.mediasafe.app.crypto.Sealed
import com.mediasafe.app.crypto.SealedReader
import com.mediasafe.app.crypto.SegmentSource
import com.mediasafe.app.storage.ArchiveLock
import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.storage.SafeFile
import com.mediasafe.app.vault.CardFile
import com.mediasafe.app.vault.DocName
import com.mediasafe.app.vault.ItemCard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Только что снятое, но ещё не отправленное. Всё уже зашифровано: съёмка можно прервать, телефон выключить,
 * а снимки дождутся. Видны они, только пока архив открыт.
 */
class Drafts(private val folder: File, private val lock: ArchiveLock, private val packer: Packer) {
    private val _state = MutableStateFlow<List<SealedItem>>(emptyList())

    /** От старых к новым. */
    val state: StateFlow<List<SealedItem>> = _state.asStateFlow()

    fun open() {
        val key = lock.lease() ?: return
        try {
            // Пока папки перечитываются, новый снимок может лечь туда же.
            synchronized(this) { _state.value = folder.listFiles().orEmpty().mapNotNull { read(it, key) }.sortedBy { it.item.at } }
        } finally {
            key.erase()
        }
    }

    fun close() {
        _state.value = emptyList()
    }

    private fun placeOf(id: String) = File(folder, id)

    private fun read(place: File, key: ArchiveKey): SealedItem? {
        // Без карточки там только обрывок: приложение остановили посреди шифрования.
        val card = place.listFiles().orEmpty().firstOrNull { it.name.endsWith(DocName.CARD_KIND) } ?: return null.also { if (place.name !in busy) place.deleteRecursively() }
        return try {
            val opened = CardFile.unpack(card.readBytes(), DocName.parse(card.name)!!, key.of(KeyPurpose.CARD))
            val item = opened?.card as? ItemCard ?: return null
            // Миниатюра без самого снимка только сбивала бы с толку.
            if ((0 until item.parts).all { File(place, DocName.data(item.id, it).toString()).exists() }) SealedItem(item, opened.thumb) else throw IOException("lost")
        } catch (e: IOException) {
            ErrorLog.write("Неотправленный снимок", e)
            null
        }
    }

    private val busy = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Шифрует снятое и кладёт к остальному. Ключ берут до съёмки: архив могут запереть, пока идёт запись.
     *
     * @param id номер будущего материала. Если снимок с таким номером здесь уже есть, это он и есть.
     */
    suspend fun add(key: ArchiveKey, source: Source, facts: Facts, id: String = DocName.newId()) {
        if (placeOf(id).exists()) return
        val name = DocName.newId()
        val temp = placeOf(name).apply { mkdirs() }
        busy += name
        try {
            val sealed = packer.seal(key, source, facts, temp, id) { }
            val card = DocName.card(DocName.newId())
            SafeFile.write(File(temp, card.toString()), CardFile.pack(sealed.item, sealed.thumb, card, key.of(KeyPurpose.CARD)))
            synchronized(this) {
                if (!temp.renameTo(placeOf(id))) throw IOException("rename failed")
                if (lock.key() != null) _state.update { known -> known.filter { it.item.id != id } + sealed }
            }
        } catch (e: Exception) {
            temp.deleteRecursively()
            throw e
        } finally {
            busy -= name
        }
    }

    fun remove(item: SealedItem) {
        placeOf(item.item.id).deleteRecursively()
        _state.update { known -> known.filter { it.item.id != item.item.id } }
    }

    /**
     * Отправляет выбранное. Повторов здесь не бывает: каждый кадр единственный.
     * @throws IOException что-то не ушло и осталось на месте. Остальное отправлено.
     */
    fun send(items: List<SealedItem>, chatId: Long, category: String, comment: String) {
        val key = checkNotNull(lock.lease()) { "Архив заперт" }
        var trouble: IOException? = null
        try {
            for (item in items) try {
                packer.post(key, chatId, item, Draft(item.item.name, category, comment), placeOf(item.item.id))
                _state.update { known -> known.filter { it.item.id != item.item.id } }
            } catch (e: IOException) {
                trouble = e
            }
        } finally {
            key.erase()
        }
        trouble?.let { throw it }
    }

    /** Читатель неотправленного материала. Закрыть его обязан тот, кто открыл. */
    fun reader(item: ItemCard): SealedReader {
        val key = lock.lease() ?: throw IOException("Архив заперт")
        val content = key.of(KeyPurpose.CONTENT)
        key.erase()
        try {
            return SealedReader((0 until item.parts).map { FileSource(File(placeOf(item.id), DocName.data(item.id, it).toString())) }, content) { DocName.data(item.id, it).bound(item.parts) }
        } finally {
            content.fill(0)
        }
    }

    private class FileSource(private val file: File) : SegmentSource {
        override val length = file.length()
        override fun read(segment: Int): ByteArray = RandomAccessFile(file, "r").use {
            it.seek(segment.toLong() * Sealed.SEGMENT)
            ByteArray(minOf(Sealed.SEGMENT.toLong(), length - it.filePointer).toInt()).also(it::readFully)
        }
        override fun discard(segment: Int) = false
    }
}
