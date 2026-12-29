package com.mediasafe.app.crypto

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer

/** Группа, которую второе устройство подключит само. */
data class LinkedGroup(val id: Long, val title: String, val isChannel: Boolean)

/** Что нужно, чтобы войти в Telegram и найти архив. */
data class LinkInfo(val apiId: Int, val apiHash: String, val phone: String, val groups: List<LinkedGroup>) {
    /** Чтобы ключи и номер не попали в журнал, если кто-то выведет запись целиком. */
    override fun toString() = "Подключение, групп: ${groups.size}"
}

/** Прочитанный код. Ключ стирает тот, кто его взял. */
class Link(val key: ArchiveKey, val info: LinkInfo)

/**
 * Код, по которому второе устройство подключается само: ключ архива, api_id и api_hash, номер и группы. Всё это
 * завёрнуто паролем архива. Через интернет код не идёт: его читает камера прямо с экрана.
 */
object LinkCode {
    private const val MARK = "MSLINK1"

    /** Чем больше записано, тем мельче клетки и тем труднее камере. Остальные группы добавляют из списка. */
    private const val MOST_GROUPS = 6

    /** Настоящее название второе устройство узнает у Telegram. Это видно, только пока связи нет. */
    private const val LONGEST_TITLE = 32

    fun wrap(key: ArchiveKey, info: LinkInfo, password: String, cost: PasswordCost = PasswordCost.USUAL): String {
        val plain = ByteBuffer.allocate(2048)
        fun put(text: String) {
            val letters = text.toByteArray()
            require(letters.size < 256) { "Слишком длинно" }
            plain.put(letters.size.toByte()).put(letters)
        }
        try {
            key.expose { plain.put(it) }
            plain.putInt(info.apiId)
            put(info.apiHash)
            put(info.phone)
            plain.put(minOf(info.groups.size, MOST_GROUPS).toByte())
            for (group in info.groups.take(MOST_GROUPS)) {
                plain.putLong(group.id).put(if (group.isChannel) 1 else 0)
                put(group.title.take(LONGEST_TITLE))
            }
            val whole = plain.array().copyOf(plain.position())
            return PasswordSeal.seal(MARK, whole, password, cost).also { whole.fill(0) }
        } finally {
            plain.array().fill(0)
        }
    }

    /** Похожа ли строка на такой код. Пароль для этого не нужен. */
    fun looks(text: String) = (PasswordSeal.sizeOf(MARK, text) ?: 0) > ArchiveKey.SIZE

    /** Null, если пароль неверный или код испорчен. То, что допишет в конец более новая версия, пропускается. */
    fun unwrap(text: String, password: String): Link? {
        val data = PasswordSeal.open(MARK, text, password) ?: return null
        val plain = ByteBuffer.wrap(data)
        fun text() = String(ByteArray(plain.get().toInt() and 0xFF).also(plain::get))
        val master = ByteArray(ArchiveKey.SIZE)
        return try {
            plain.get(master)
            val (id, hash, phone) = Triple(plain.getInt(), text(), text())
            val groups = List(plain.get().toInt() and 0xFF) {
                val chat = plain.getLong()
                val isChannel = plain.get().toInt() == 1
                LinkedGroup(chat, text(), isChannel)
            }
            Link(ArchiveKey(master), LinkInfo(id, hash, phone, groups))
        } catch (_: BufferUnderflowException) {
            null
        } finally {
            master.fill(0)
            data.fill(0)
        }
    }
}
