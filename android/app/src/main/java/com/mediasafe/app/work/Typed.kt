package com.mediasafe.app.work

import com.mediasafe.app.crypto.KeyPurpose
import com.mediasafe.app.crypto.Sealed
import com.mediasafe.app.storage.ArchiveLock
import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.storage.SafeFile
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

/**
 * Набранные, но не отправленные сообщения. Архив запирается сам, и без этого недописанное пропадало бы. Здесь оно
 * дожидается зашифрованным ключом архива.
 */
class Typed(private val file: File, private val lock: ArchiveLock) {
    /** Пусто, если архив заперт или запись сделана другим ключом. */
    fun load(): Map<String, String> = withKey { key ->
        try {
            SafeFile.read(file)?.let { Json.decodeFromString<Map<String, String>>(String(Sealed.open(it, key, BOUND))) }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }.orEmpty()

    fun save(texts: Map<String, String>) {
        withKey { key ->
            try {
                if (texts.isEmpty()) file.delete() else SafeFile.write(file, Sealed.seal(Json.encodeToString(texts).toByteArray(), key, BOUND))
            } catch (e: IOException) {
                ErrorLog.write("Черновик сообщения", e)
            }
        }
    }

    private fun <T> withKey(work: (ByteArray) -> T): T? {
        val archive = lock.lease() ?: return null
        val key = archive.of(KeyPurpose.CATALOG)
        try {
            return work(key)
        } finally {
            key.fill(0)
            archive.erase()
        }
    }

    private companion object {
        val BOUND = "mediasafe/v1/typed".toByteArray()
    }
}
