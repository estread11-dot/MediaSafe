package com.mediasafe.app.crypto

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Насколько тяжело перебирать пароли. Записывается рядом с ключом, поэтому потом её можно усилить. */
data class PasswordCost(val memoryKb: Int, val passes: Int, val lanes: Int) {
    /** Строка приходит извне. Нелепые значения не должны ни ослабить ключ, ни повесить приложение. */
    val isSane get() = memoryKb in 8 * 1024..1024 * 1024 && passes in 1..20 && lanes in 1..8

    companion object {
        val USUAL = PasswordCost(64 * 1024, 3, 1)
    }
}

/**
 * Главный ключ, завёрнутый паролем: для другого устройства и на случай поломки этого. Одна и та же строка
 * лежит в файле .mskey и в QR-коде. Без пароля она бесполезна.
 */
object RecoveryKey {
    private const val MARK = "MSKEY1"
    private const val SALT = 16
    private const val NONCE = 12

    fun wrap(key: ArchiveKey, password: String, cost: PasswordCost = PasswordCost.USUAL): String {
        val salt = random(SALT)
        val nonce = random(NONCE)
        val head = "$MARK.${encode(salt)}.${cost.memoryKb}.${cost.passes}.${cost.lanes}"
        val lid = stretch(password, salt, cost)
        try {
            val wrapped = key.expose { cipher(Cipher.ENCRYPT_MODE, lid, nonce, head).doFinal(it) }
            return "$head.${encode(nonce)}.${encode(wrapped)}"
        } finally {
            lid.fill(0)
        }
    }

    /** Похожа ли строка на ключ восстановления. Пароль для этого не нужен. */
    fun looks(text: String) = read(text) != null

    /** Null, если пароль неверный или запись испорчена: отличить одно от другого нельзя. */
    fun unwrap(text: String, password: String): ArchiveKey? {
        val record = read(text) ?: return null
        val lid = stretch(password, record.salt, record.cost)
        try {
            val master = cipher(Cipher.DECRYPT_MODE, lid, record.nonce, record.head).doFinal(record.wrapped)
            return ArchiveKey(master).also { master.fill(0) }
        } catch (_: GeneralSecurityException) {
            return null
        } finally {
            lid.fill(0)
        }
    }

    private class Written(val head: String, val salt: ByteArray, val cost: PasswordCost, val nonce: ByteArray, val wrapped: ByteArray)

    private fun read(text: String): Written? {
        val fields = text.trim().split('.')
        if (fields.size != 7 || fields[0] != MARK) return null
        val (memory, passes, lanes) = fields.subList(2, 5).map { field -> field.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toIntOrNull() ?: return null }
        val cost = PasswordCost(memory, passes, lanes)
        return try {
            Written(fields.take(5).joinToString("."), decode(fields[1]), cost, decode(fields[5]), decode(fields[6]))
                .takeIf { cost.isSane && it.salt.size == SALT && it.nonce.size == NONCE && it.wrapped.size == ArchiveKey.SIZE + Sealed.TAG }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun cipher(mode: Int, lid: ByteArray, nonce: ByteArray, head: String) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(lid, "AES"), GCMParameterSpec(Sealed.TAG * 8, nonce))
        updateAAD(head.toByteArray())
    }

    /** Argon2id: каждая попытка угадать пароль стоит времени и памяти. */
    private fun stretch(password: String, salt: ByteArray, cost: PasswordCost): ByteArray {
        val letters = Normalizer.normalize(password, Normalizer.Form.NFC).toByteArray()
        try {
            val generator = Argon2BytesGenerator()
            generator.init(
                Argon2Parameters.Builder(Argon2Parameters.ARGON2_id).withVersion(Argon2Parameters.ARGON2_VERSION_13)
                    .withSalt(salt).withMemoryAsKB(cost.memoryKb).withIterations(cost.passes).withParallelism(cost.lanes).build(),
            )
            return ByteArray(32).also { generator.generateBytes(letters, it) }
        } finally {
            letters.fill(0)
        }
    }

    private fun random(size: Int) = ByteArray(size).also(SecureRandom()::nextBytes)
    private fun encode(data: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(data)
    private fun decode(text: String): ByteArray = Base64.getUrlDecoder().decode(text)
}
