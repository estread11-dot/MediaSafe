package com.mediasafe.app.ui

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.mediasafe.app.storage.ArchiveLock
import com.mediasafe.app.storage.ErrorLog
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Отпечаток пальца или лицо вместо пароля. Ключ, которым завёрнута вторая копия главного ключа, лежит в
 * защищённом хранилище Android и работает только сразу после проверки. Если в телефон добавят новый палец,
 * он перестаёт работать совсем, и придётся ввести пароль.
 */
object Finger {
    private const val ALIAS = "mediasafe-finger"
    private const val PROVIDER = "AndroidKeyStore"

    fun available(activity: FragmentActivity) = BiometricManager.from(activity).canAuthenticate(BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS

    fun enable(activity: FragmentActivity, lock: ArchiveLock, done: (String?) -> Unit) {
        val cipher = try {
            cipher().apply { init(Cipher.ENCRYPT_MODE, freshKey()) }
        } catch (e: GeneralSecurityException) {
            ErrorLog.write("Отпечаток", e)
            return done("Телефон не дал включить вход по отпечатку.")
        }
        ask(activity, "Вход по отпечатку", "Подтвердите, что это вы", "Отмена", cipher, { done(it) }) { allowed ->
            lock.rememberFinger(allowed)
            done(null)
        }
    }

    /** Сообщение null — всё получилось или пользователь передумал. */
    fun unlock(activity: FragmentActivity, lock: ArchiveLock, done: (String?) -> Unit) {
        val iv = lock.fingerIv() ?: return done(null)
        val cipher = try {
            cipher().apply { init(Cipher.DECRYPT_MODE, key() ?: throw KeyPermanentlyInvalidatedException(), GCMParameterSpec(128, iv)) }
        } catch (_: KeyPermanentlyInvalidatedException) {
            lock.forgetFinger()
            return done("В телефоне изменились отпечатки. Введите пароль, а потом включите вход по отпечатку заново.")
        } catch (e: GeneralSecurityException) {
            ErrorLog.write("Отпечаток", e)
            return done("Отпечаток сейчас не работает. Введите пароль.")
        }
        ask(activity, "МедиаСейф", "Откройте архив", "Ввести пароль", cipher, { done(it) }) { allowed -> done(if (lock.unlock(allowed)) null else "Отпечаток не подошёл. Введите пароль.") }
    }

    private fun ask(activity: FragmentActivity, title: String, text: String, cancel: String, cipher: Cipher, failed: (String?) -> Unit, passed: (Cipher) -> Unit) {
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = passed(result.cryptoObject!!.cipher!!)
            override fun onAuthenticationError(code: Int, message: CharSequence) =
                failed(if (code in setOf(BiometricPrompt.ERROR_USER_CANCELED, BiometricPrompt.ERROR_NEGATIVE_BUTTON, BiometricPrompt.ERROR_CANCELED)) null else message.toString())
        }
        val info = BiometricPrompt.PromptInfo.Builder().setTitle(title).setSubtitle(text).setNegativeButtonText(cancel).setAllowedAuthenticators(BIOMETRIC_STRONG).setConfirmationRequired(false).build()
        BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), callback).authenticate(info, BiometricPrompt.CryptoObject(cipher))
    }

    private fun cipher() = Cipher.getInstance("AES/GCM/NoPadding")
    private fun key() = KeyStore.getInstance(PROVIDER).apply { load(null) }.getKey(ALIAS, null) as? SecretKey

    private fun freshKey(): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply {
        init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256)
                .setUserAuthenticationRequired(true).setInvalidatedByBiometricEnrollment(true).build(),
        )
    }.generateKey()
}
