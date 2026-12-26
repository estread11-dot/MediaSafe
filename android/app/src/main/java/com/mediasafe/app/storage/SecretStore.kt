package com.mediasafe.app.storage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.SecureRandom
import java.util.Base64

@Serializable
class Secrets(
    val apiId: Int = 0,
    val apiHash: String = "",

    /** Ключ, которым TDLib шифрует сеанс на диске. */
    val databaseKey: String = "",
) {
    val hasKeys: Boolean get() = apiId != 0 && apiHash.isNotEmpty()

    fun copy(apiId: Int = this.apiId, apiHash: String = this.apiHash) = Secrets(apiId, apiHash, databaseKey)

    /** Чтобы ключи не попали в журнал, если кто-то выведет запись целиком. */
    override fun toString() = if (hasKeys) "Ключи введены" else "Ключей нет"
}

/** api_id, api_hash и ключ сеанса. На диске зашифрованы ключом из защищённого хранилища Android. */
class SecretStore(private val file: File, private val cipher: DeviceCipher) {
    private val turn = Mutex()
    private var known: Secrets? = null

    suspend fun current(): Secrets = withContext(Dispatchers.IO) {
        try {
            turn.withLock { load() }
        } catch (e: VaultSilentException) {
            // Ключи на месте, просто сейчас их не прочитать.
            ErrorLog.write("Ключи Telegram", e)
            Secrets()
        }
    }

    /** @throws VaultSilentException прежнюю запись сейчас не прочитать, а затирать её нельзя. */
    suspend fun update(change: (Secrets) -> Secrets) = withContext(Dispatchers.IO) {
        turn.withLock {
            val next = change(load())
            write(next)
            known = next
        }
    }

    private fun load(): Secrets {
        known?.let { return it }
        val saved = try {
            SafeFile.read(file)?.let(cipher::unprotect)?.let { Json.decodeFromString<Secrets>(String(it)) }
        } catch (_: IllegalArgumentException) {
            null
        }
        val secrets = saved ?: Secrets(databaseKey = Base64.getEncoder().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes)))
        // Если запись есть, но не расшифровалась, не затираем её: сбой хранилища бывает временным.
        if (!file.exists()) write(secrets)
        return secrets.also { known = it }
    }

    private fun write(secrets: Secrets) = SafeFile.write(file, cipher.protect(Json.encodeToString(secrets).toByteArray()))
}
