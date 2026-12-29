package com.mediasafe.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

/** Переходы в настоящее приложение Telegram. */
object Telegram {
    /** У закрытых групп и каналов номер в ссылке пишется без «-100» в начале. */
    private const val SHIFT = -1_000_000_000_000

    /** Чат, в который сам Telegram присылает коды для входа: у него служебный номер +42777. */
    fun openCodes(context: Context) = open(context, "tg://resolve?phone=42777")

    /** Показывает группу такой, какой её видит Telegram: в ней один шифр. */
    fun openGroup(context: Context, chatId: Long) = open(context, "tg://privatepost?channel=${SHIFT - chatId}&post=1")

    /** Ложь, если Telegram на телефоне нет. */
    private fun open(context: Context, link: String): Boolean = try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}
