package com.mediasafe.app.vault

import java.security.SecureRandom

/**
 * Имя файла в Telegram. Оно случайное и ничего не говорит о содержимом. По нему приложение узнаёт свои файлы
 * среди чужих и понимает, дошёл ли файл, если связь оборвалась посреди ответа.
 *
 * @param id 32 шестнадцатеричных знака.
 * @param part номер части оригинала. У карточки минус один.
 */
data class DocName(val id: String, val part: Int) {
    val isCard get() = part == CARD

    /** Связанные данные шифрования: файл годится только на своём месте. */
    fun bound(parts: Int = 1): ByteArray = (if (isCard) "mediasafe/v1/card/$id" else "mediasafe/v1/content/$id/$part/$parts").toByteArray()

    override fun toString() = if (isCard) "$id$CARD_KIND" else "$id-$part$DATA_KIND"

    companion object {
        private const val CARD = -1
        const val CARD_KIND = ".msc"
        const val DATA_KIND = ".msd"
        private val pattern = Regex("([0-9a-f]{32})(?:-(0|[1-9][0-9]{0,3})\\.msd|\\.msc)")

        fun newId(): String = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        fun card(id: String) = DocName(id, CARD)
        fun data(id: String, part: Int) = DocName(id, part)

        /** Null, если файл положил в группу кто-то другой. */
        fun parse(name: String): DocName? {
            val match = pattern.matchEntire(name) ?: return null
            val (id, part) = match.destructured
            return if (part.isEmpty()) card(id) else data(id, part.toInt())
        }
    }
}
