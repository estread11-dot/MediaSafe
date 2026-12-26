package com.mediasafe.app.storage

import com.mediasafe.app.telegram.TdError
import java.io.File
import java.io.IOException
import java.time.LocalDateTime

/**
 * Журнал сбоев самого приложения. Он открыт, поэтому в него попадает только вид сбоя и место в программе.
 * Сообщения системы туда не пишутся: в них бывают названия и пути файлов.
 */
object ErrorLog {
    private const val MAX_SIZE = 256 * 1024L

    @Volatile
    private var file: File? = null

    fun open(place: File) {
        file = place
    }

    @Synchronized
    fun write(place: String, error: Throwable) {
        val log = file ?: return
        try {
            if (log.length() > MAX_SIZE) log.delete()
            log.parentFile?.mkdirs()
            log.appendText("${LocalDateTime.now()} $place\n${describe(error)}\n")
        } catch (_: IOException) {
        }
    }

    private fun describe(error: Throwable) = buildString {
        var reason: Throwable? = error
        while (reason != null) {
            append(reason.javaClass.name)
            val text = reason.message.orEmpty()
            // Коды отказов Telegram безобидны: «PHONE_CODE_INVALID», «FLOOD_WAIT_15».
            if (reason is TdError && text.all { it.isLetterOrDigit() && it < '\u007f' || it in "_ :'" }) append(' ').append(reason.code).append(' ').append(text)
            append('\n')
            reason.stackTrace.take(24).forEach { append("  ").append(it).append('\n') }
            reason = reason.cause
        }
    }
}
