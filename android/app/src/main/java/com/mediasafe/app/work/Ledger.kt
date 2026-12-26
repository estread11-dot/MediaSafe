package com.mediasafe.app.work

import com.mediasafe.app.crypto.ArchiveKey
import com.mediasafe.app.crypto.KeyPurpose
import com.mediasafe.app.crypto.Sealed
import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.storage.SafeFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

/** Выбранный файл в записи на диске. [place] — по чему его потом найти. */
@Serializable
class LedgerEntry(val chatId: Long, val place: String, val name: String, val category: String, val comment: String, val created: String)

/**
 * Что пользователь выбрал, а приложение ещё не приняло. Android может закрыть приложение посреди работы, и без
 * этой записи человек думал бы, что в архив попало всё. Названия зашифрованы ключом архива.
 */
class Ledger(private val file: File) {

    fun read(archive: ArchiveKey): List<LedgerEntry> {
        val data = SafeFile.read(file) ?: return emptyList()
        val key = archive.of(KeyPurpose.CATALOG)
        return try {
            Json.decodeFromString<List<LedgerEntry>>(String(Sealed.open(data, key, BOUND)))
        } catch (e: IOException) {
            ErrorLog.write("Список выбранных файлов", e)
            emptyList()
        } catch (e: IllegalArgumentException) {
            ErrorLog.write("Список выбранных файлов", e)
            emptyList()
        } finally {
            key.fill(0)
        }
    }

    fun write(archive: ArchiveKey, entries: List<LedgerEntry>) {
        if (entries.isEmpty()) {
            file.delete()
            return
        }
        val key = archive.of(KeyPurpose.CATALOG)
        try {
            SafeFile.write(file, Sealed.seal(Json.encodeToString(entries).toByteArray(), key, BOUND))
        } catch (e: IOException) {
            // Работа идёт и без записи, а следующая попытка будет уже через несколько секунд.
            ErrorLog.write("Список выбранных файлов", e)
        } finally {
            key.fill(0)
        }
    }

    private companion object {
        val BOUND = "mediasafe/v1/import".toByteArray()
    }
}
