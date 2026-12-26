package com.mediasafe.app.work

import com.mediasafe.app.crypto.ArchiveKey
import com.mediasafe.app.crypto.KeyPurpose
import com.mediasafe.app.crypto.Sealed
import com.mediasafe.app.media.Scratch
import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.storage.SafeFile
import com.mediasafe.app.vault.DocName
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.Base64

/**
 * Записанные видео, которые ещё не переехали в архив. Ключ от каждой записи лежит рядом с ней, зашифрованный
 * ключом архива. Поэтому законченная запись дождётся своего часа, даже если Android закрыл приложение или в
 * телефоне кончилось место.
 */
class Recordings(private val folder: File, private val drafts: Drafts, private val probe: (Scratch) -> Facts) {
    @Serializable
    private class Note(val name: String, val key: String, val size: Long)

    private val turn = Mutex()

    init {
        // Видео, запись которого оборвалась, не откроет ни один плеер: главное в MP4 пишется в самом конце.
        folder.listFiles().orEmpty().filter { !noteOf(it).exists() && !it.name.endsWith(NOTE) }.forEach { it.delete() }
    }

    private val _left = MutableStateFlow(waiting().size)

    /** Сколько законченных записей ещё не в архиве. */
    val left: StateFlow<Int> = _left.asStateFlow()

    private fun noteOf(file: File) = File(file.path + NOTE)
    private fun boundOf(file: File) = "mediasafe/v1/scratch/${file.name}".toByteArray()
    private fun waiting() = folder.listFiles().orEmpty().filter { noteOf(it).exists() }.sortedBy { it.lastModified() }

    /** Черновик для новой записи. Имя у него такое же, каким будет номер материала. */
    fun begin() = Scratch(File(folder.apply { mkdirs() }, DocName.newId()))

    /** Запись закончена. С этой минуты она не пропадёт. */
    fun keep(key: ArchiveKey, scratch: Scratch, name: String) {
        val label = scratch.finish()
        val sealing = key.of(KeyPurpose.CATALOG)
        try {
            val note = Note(name, Base64.getEncoder().encodeToString(label.key), label.size)
            SafeFile.write(noteOf(scratch.file), Sealed.seal(Json.encodeToString(note).toByteArray(), sealing, boundOf(scratch.file)))
        } finally {
            sealing.fill(0)
            label.key.fill(0)
        }
        scratch.close()
        _left.value = waiting().size
    }

    /**
     * Переносит записи в архив. Что не поместилось, остаётся до следующего раза.
     * @throws IOException не всё удалось перенести.
     */
    suspend fun settle(key: ArchiveKey) = turn.withLock {
        var trouble: IOException? = null
        for (file in waiting()) try {
            val note = read(file, key)
            val label = Scratch.Label(Base64.getDecoder().decode(note.key), note.size)
            Scratch(file, label).use { scratch -> drafts.add(key, Movie(note.name, scratch), probe(scratch), file.name) }
            label.key.fill(0)
            file.delete()
            noteOf(file).delete()
        } catch (e: IOException) {
            ErrorLog.write("Записанное видео", e)
            trouble = e
        } finally {
            _left.value = waiting().size
        }
        trouble?.let { throw it }
    }

    private fun read(file: File, key: ArchiveKey): Note {
        val sealing = key.of(KeyPurpose.CATALOG)
        try {
            return Json.decodeFromString(String(Sealed.open(noteOf(file).readBytes(), sealing, boundOf(file))))
        } catch (e: IllegalArgumentException) {
            throw IOException(e)
        } finally {
            sealing.fill(0)
        }
    }

    private class Movie(override val name: String, private val scratch: Scratch) : Source {
        override val size get() = scratch.size
        override fun open() = scratch.stream()
    }

    private companion object {
        const val NOTE = ".note"
    }
}
