package com.mediasafe.app.ui

import com.mediasafe.app.crypto.SealBrokenException
import com.mediasafe.app.crypto.SourceException
import com.mediasafe.app.media.PhotoUnreadableException
import com.mediasafe.app.storage.KeyLostException
import com.mediasafe.app.storage.VaultSilentException
import com.mediasafe.app.telegram.Refusal
import com.mediasafe.app.telegram.TdError
import java.io.FileNotFoundException
import java.io.IOException

/** Объяснения простыми словами вместо кодов Telegram и Android. */
object Messages {
    const val HASH_LENGTH = 32
    const val SELF_DELETING = "AUTO_DELETE_IS_ON"
    const val OFFLINE = "Нет связи с Telegram. Проверьте интернет. Если Telegram у вас работает только через VPN, включите VPN."

    /** Так путают при наборе вручную. В api_hash бывают только цифры и буквы от a до f, поэтому замена однозначна. */
    private val lookalikes = mapOf('а' to 'a', 'с' to 'c', 'е' to 'e', 'о' to '0', 'o' to '0', 'l' to '1', 'i' to '1')

    /** Любая беда одной фразой. */
    fun of(error: Throwable): String = when (error) {
        is TdError -> of(Refusal.of(error))
        is SourceException -> of(error.cause ?: IOException())
        is SealBrokenException -> "Файл повреждён или зашифрован другим ключом. Показать его нельзя."
        is PhotoUnreadableException -> "Телефон не умеет открывать такую картинку. Сохраните её копию и откройте в другой программе."
        is KeyLostException -> "Телефон больше не может прочитать ключ архива: так бывает после сброса его защищённого хранилища. Нажмите «Забыли пароль?», отвяжите архив и откройте его ключом восстановления."
        is VaultSilentException -> "Защищённое хранилище телефона не отвечает. Попробуйте ещё раз, а если не поможет, перезагрузите телефон."
        is FileNotFoundException -> "Файла нет на месте."
        is SecurityException -> "Телефон не пускает к этому файлу."
        is IOException -> when {
            "ENOSPC" in error.message.orEmpty() || "No space" in error.message.orEmpty() -> "В телефоне закончилась память."
            error.message == "cut" -> "Файл прочитался не целиком. Если он лежит в облаке, сначала скачайте его в телефон."
            else -> "Файл не читается."
        }
        else -> "Не получилось. Попробуйте ещё раз."
    }

    fun of(refusal: Refusal): String = when (refusal.reason) {
        Refusal.Reason.BUSY -> "Слишком много запросов. Telegram просит подождать ${Words.wait(if (refusal.retryAfterSeconds > 0) refusal.retryAfterSeconds else 60.0)}."
        Refusal.Reason.NETWORK -> OFFLINE
        Refusal.Reason.SIGNED_OUT -> "Вход в Telegram завершён. Войдите ещё раз."
        Refusal.Reason.NO_GROUP -> "Группа недоступна: её удалили или вы из неё вышли."
        Refusal.Reason.NO_RIGHTS -> "В этой группе вам не разрешено отправлять файлы."
        Refusal.Reason.REJECTED -> when {
            "CHANNELS_TOO_MUCH" in refusal.text -> "У вас слишком много групп и каналов. Выйдите из ненужных в Telegram и попробуйте снова."
            refusal.text == "Not Found" -> "В Telegram этого файла больше нет."
            refusal.text == SELF_DELETING -> "Сообщения в этой группе Telegram стирает сам, и архив пропал бы вместе с ними. Выключите в Telegram автоудаление (оно в настройках группы) и выберите её снова."
            refusal.text.any { it in 'а'..'я' } -> refusal.text + "."
            else -> "Telegram ответил: ${refusal.text}"
        }
    }

    /** Отказ во время входа в аккаунт. */
    fun signIn(error: TdError): String {
        fun has(mark: String) = error.message.orEmpty().contains(mark, ignoreCase = true)
        return when {
            has("API_ID_INVALID") || has("api_id") -> "api_id или api_hash не подходят. Сверьте их с my.telegram.org."
            has("API_ID_PUBLISHED_FLOOD") -> "Telegram ограничил вход с этими ключами. Проверьте, что api_id и api_hash ваши собственные."
            has("PHONE_NUMBER_INVALID") -> "Номер не подходит. Напишите его целиком, с плюсом и кодом страны."
            has("PHONE_NUMBER_BANNED") -> "Этот номер заблокирован в Telegram."
            has("PHONE_CODE_EXPIRED") -> "Код устарел. Запросите новый."
            has("PASSWORD_HASH_INVALID") -> "Пароль не подошёл."
            has("CODE_INVALID") || has("CODE_EMPTY") -> "Код не подошёл. Проверьте цифры."
            has("UPDATE_APP_TO_LOGIN") -> "Telegram требует более новую версию приложения."
            else -> of(error)
        }
    }

    /** Оставляет в набранном только то, что бывает в api_hash. */
    fun cleanHash(typed: String) = typed.lowercase().map { lookalikes[it] ?: it }.filter { it in '0'..'9' || it in 'a'..'f' }.take(HASH_LENGTH).joinToString("")
}
