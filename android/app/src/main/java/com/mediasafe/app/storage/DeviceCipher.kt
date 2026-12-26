package com.mediasafe.app.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Шифрует данные так, чтобы прочитать их могло только это приложение на этом телефоне. */
interface DeviceCipher {
    fun protect(data: ByteArray): ByteArray

    /**
     * Null, если запись испорчена или ключа от неё больше нет.
     * @throws IOException хранилище телефона не ответило. Запись цела, и позже она прочитается.
     */
    fun unprotect(data: ByteArray): ByteArray?
}

/** Защищённое хранилище телефона не отвечает. Так бывает, когда оно занято или перезапускается. */
class VaultSilentException(cause: Exception) : IOException("Keystore", cause)

private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val IV = 12

/**
 * Ключ шифрования лежит в защищённом хранилище Android и не покидает его. Что бы ни случилось, приложение его
 * не стирает: вместе с ним пропало бы всё, что им зашифровано.
 */
class KeystoreCipher(private val alias: String) : DeviceCipher {

    override fun protect(data: ByteArray): ByteArray = patiently {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, known() ?: create()) }
        cipher.iv + cipher.doFinal(data)
    }

    override fun unprotect(data: ByteArray): ByteArray? = if (data.size <= IV) null else patiently {
        val key = known()
        if (key == null) null else try {
            Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, IV)) }.doFinal(data, IV, data.size - IV)
        } catch (_: AEADBadTagException) {
            null
        }
    }

    private fun <T> patiently(work: () -> T): T {
        var last: Exception? = null
        repeat(ATTEMPTS) { attempt ->
            if (attempt > 0) Thread.sleep(PAUSE_MILLIS shl attempt)
            try {
                return work()
            } catch (e: GeneralSecurityException) {
                last = e
            } catch (e: ProviderException) {
                last = e
            }
        }
        throw VaultSilentException(last!!)
    }

    private fun known(): SecretKey? = KeyStore.getInstance(PROVIDER).apply { load(null) }.getKey(alias, null) as? SecretKey

    private fun create(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ATTEMPTS = 5
        const val PAUSE_MILLIS = 40L
    }
}

/**
 * Шифр для очереди и ключей Telegram. Его собственный ключ завёрнут защищённым хранилищем и достаётся оттуда
 * один раз за запуск: хранилище отвечает небыстро, а записей в очереди бывают сотни.
 */
class WorkCipher(private val file: File, private val vault: DeviceCipher) : DeviceCipher {
    private val random = SecureRandom()

    // Если хранилище не ответило, значение не запоминается, и в следующий раз мы спросим его снова.
    private val key by lazy {
        val saved = if (file.exists()) vault.unprotect(file.readBytes()) else null
        SecretKeySpec(saved ?: ByteArray(32).also(random::nextBytes).also { SafeFile.write(file, vault.protect(it)) }, "AES")
    }

    override fun protect(data: ByteArray): ByteArray {
        val iv = ByteArray(IV).also(random::nextBytes)
        return iv + Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)) }.doFinal(data)
    }

    override fun unprotect(data: ByteArray): ByteArray? = if (data.size <= IV) null else try {
        Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, IV)) }.doFinal(data, IV, data.size - IV)
    } catch (_: GeneralSecurityException) {
        null
    }
}
