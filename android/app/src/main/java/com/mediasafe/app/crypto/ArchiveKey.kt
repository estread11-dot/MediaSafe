package com.mediasafe.app.crypto

import com.google.crypto.tink.subtle.Hkdf
import java.security.MessageDigest
import java.security.SecureRandom

/** Для чего нужен рабочий ключ. Названия входят в формат архива, менять их нельзя. */
enum class KeyPurpose(val label: String) {
    CONTENT("content"), CARD("card"), CATALOG("catalog"), FINGERPRINT("fingerprint")
}

/**
 * Главный ключ архива. Сам он ничего не шифрует: из него выводятся рабочие ключи. На диск и в Telegram
 * он в открытом виде не попадает, а при блокировке приложения стирается из памяти.
 */
class ArchiveKey(master: ByteArray) {
    private val master = master.copyOf()

    @Volatile
    var isErased = false
        private set

    init {
        require(master.size == SIZE) { "Главный ключ должен занимать $SIZE байта" }
    }

    /** Рабочий ключ. Кто его взял, тот и стирает. */
    fun of(purpose: KeyPurpose): ByteArray {
        check(!isErased) { "Ключ уже стёрт" }
        return Hkdf.computeHkdf("HMACSHA256", master, ByteArray(0), "mediasafe/v1/${purpose.label}".toByteArray(), SIZE)
    }

    /** Отдаёт главный ключ тому, кто его завернёт. Копия стирается сразу после работы. */
    fun <T> expose(work: (ByteArray) -> T): T {
        check(!isErased) { "Ключ уже стёрт" }
        val copy = master.copyOf()
        try {
            return work(copy)
        } finally {
            copy.fill(0)
        }
    }

    fun copy() = expose(::ArchiveKey)

    infix fun sameAs(other: ArchiveKey) = expose { mine -> other.expose { MessageDigest.isEqual(mine, it) } }

    fun erase() {
        isErased = true
        master.fill(0)
    }

    /** Чтобы ключ не попал в журнал, если кто-то выведет объект целиком. */
    override fun toString() = if (isErased) "Ключ стёрт" else "Ключ архива"

    companion object {
        const val SIZE = 32

        fun create(): ArchiveKey {
            val fresh = ByteArray(SIZE).also(SecureRandom()::nextBytes)
            return ArchiveKey(fresh).also { fresh.fill(0) }
        }
    }
}
