package com.mediasafe.app.storage

import com.mediasafe.app.crypto.ArchiveKey
import com.mediasafe.app.crypto.LinkCode
import com.mediasafe.app.crypto.LinkInfo
import com.mediasafe.app.crypto.PasswordCost
import com.mediasafe.app.crypto.RecoveryKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import javax.crypto.Cipher

/** Замок архива на этом телефоне. */
enum class LockState {
    /** Архива здесь ещё нет: ключ надо создать или принести с другого устройства. */
    EMPTY,

    /** Ключ есть, но нужен пароль или палец. */
    LOCKED,

    OPEN,
}

/** Защищённое хранилище телефона потеряло свой ключ, и файл с ключом архива больше не прочитать. Поможет ключ восстановления. */
class KeyLostException : IOException("key.bin")

/**
 * Хранит главный ключ. На диске он завёрнут дважды: паролем и ключом из защищённого хранилища Android.
 * Для отпечатка пальца лежит вторая копия: её ключ Android отдаёт только после проверки пальца.
 */
class ArchiveLock(private val file: File, private val finger: File, private val cipher: DeviceCipher, private val cost: PasswordCost = PasswordCost.USUAL) {
    private var key: ArchiveKey? = null
    private val _state = MutableStateFlow(if (file.exists()) LockState.LOCKED else LockState.EMPTY)

    val state: StateFlow<LockState> = _state.asStateFlow()

    /** Ключ открытого архива. Null, если архив заперт. */
    @Synchronized
    fun key(): ArchiveKey? = key

    /**
     * Копия ключа для работы, которую нельзя бросить на полпути: например, шифруется большое видео.
     * Блокировка её не дожидается, а копию стирает тот, кто взял. Null, если архив заперт.
     */
    @Synchronized
    fun lease(): ArchiveKey? = key?.copy()

    /** Заводит новый архив. */
    fun create(password: String) = settle(ArchiveKey.create(), password)

    /** Принимает ключ с другого устройства. Ложь, если пароль от него неверный. */
    fun import(text: String, itsPassword: String, password: String): Boolean {
        settle(RecoveryKey.unwrap(text, itsPassword) ?: return false, password)
        return true
    }

    /** @throws IOException дело не в пароле: файл с ключом сейчас не прочитать. */
    fun unlock(password: String): Boolean {
        take(read()?.let { RecoveryKey.unwrap(it, password) } ?: return false)
        return true
    }

    /** Запирает архив и стирает ключ из памяти. */
    fun lock() {
        synchronized(this) {
            key?.erase()
            key = null
        }
        _state.value = if (file.exists()) LockState.LOCKED else LockState.EMPTY
    }

    /** Подходит ли пароль. Архив от этого не открывается и не запирается. */
    fun isRight(password: String): Boolean = read()?.let { RecoveryKey.unwrap(it, password) }?.also { it.erase() } != null

    /** Меняет пароль. Сам ключ архива прежний, поэтому перешифровывать ничего не нужно. */
    fun changePassword(old: String, next: String): Boolean {
        val opened = read()?.let { RecoveryKey.unwrap(it, old) } ?: return false
        write(opened, next)
        opened.erase()
        return true
    }

    /** Ключ восстановления для другого устройства, завёрнутый паролем. */
    fun export(password: String): String {
        val copy = checkNotNull(lease()) { "Архив заперт" }
        try {
            return RecoveryKey.wrap(copy, password, cost)
        } finally {
            copy.erase()
        }
    }

    /** Код, по которому подключится другой телефон: ключ архива и всё, что нужно для входа. */
    fun link(info: LinkInfo, password: String): String {
        val copy = checkNotNull(lease()) { "Архив заперт" }
        try {
            return LinkCode.wrap(copy, info, password, cost)
        } finally {
            copy.erase()
        }
    }

    /**
     * Принимает ключ из прочитанного кода. Ложь, если здесь уже есть другой архив: затереть его ключ нельзя, вместе
     * с ним пропал бы и сам архив.
     */
    fun adopt(brought: ArchiveKey, password: String): Boolean {
        val known = lease()
        if (known == null) {
            if (file.exists()) return false
            settle(brought.copy(), password)
            return true
        }
        return (known sameAs brought).also { known.erase() }
    }

    /** Отвязывает телефон от архива, чтобы начать заново. Прежний ключ не стирается, а откладывается рядом: вдруг пароль ещё вспомнится. */
    fun setAside() {
        lock()
        forgetFinger()
        file.renameTo(File(file.path + ".${System.currentTimeMillis()}.old"))
        _state.value = LockState.EMPTY
    }

    val hasFinger: Boolean get() = finger.exists()

    /** Начало записи: по нему шифр для чтения настраивается ещё до проверки пальца. */
    fun fingerIv(): ByteArray? = SafeFile.read(finger)?.takeIf { it.size > IV }?.copyOf(IV)

    /** [allowed] — шифр, который Android разрешил применить после проверки пальца. */
    fun rememberFinger(allowed: Cipher) {
        val copy = checkNotNull(lease()) { "Архив заперт" }
        try {
            SafeFile.write(finger, copy.expose { allowed.iv + allowed.doFinal(it) })
        } finally {
            copy.erase()
        }
    }

    fun forgetFinger() {
        finger.delete()
    }

    fun unlock(allowed: Cipher): Boolean {
        val data = SafeFile.read(finger) ?: return false
        val master = try {
            allowed.doFinal(data, IV, data.size - IV)
        } catch (e: GeneralSecurityException) {
            ErrorLog.write("Отпечаток", e)
            return false
        }
        take(ArchiveKey(master))
        master.fill(0)
        return true
    }

    private fun settle(fresh: ArchiveKey, password: String) {
        if (file.exists()) {
            // Затереть прежний ключ нельзя: вместе с ним пропал бы архив.
            fresh.erase()
            error("На этом телефоне уже есть архив")
        }
        write(fresh, password)
        take(fresh)
    }

    private fun take(opened: ArchiveKey) {
        synchronized(this) {
            key?.erase()
            key = opened
        }
        _state.value = LockState.OPEN
    }

    private fun write(key: ArchiveKey, password: String) = SafeFile.write(file, cipher.protect(RecoveryKey.wrap(key, password, cost).toByteArray()))

    private fun read(): String? = if (file.exists()) String(cipher.unprotect(file.readBytes()) ?: throw KeyLostException()) else null

    companion object {
        /** Короче пароль не годится: такой слишком легко подобрать. */
        const val SHORTEST_PASSWORD = 8
        private const val IV = 12
    }
}
