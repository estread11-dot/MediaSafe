package com.mediasafe.app.vault

import com.mediasafe.app.crypto.SealBrokenException
import com.mediasafe.app.crypto.Sealed
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

enum class ItemType(val label: String) {
    PHOTO("photo"), VIDEO("video"), AUDIO("audio"), FILE("file");

    companion object {
        fun of(label: String) = entries.firstOrNull { it.label == label } ?: FILE
    }
}

/** Запись архива. Чтобы изменить её, отправляется новая карточка с большим номером правки. */
sealed interface Card {
    val id: String
    val rev: Int

    /** Когда сделана эта правка. */
    val at: OffsetDateTime

    /** Поля, которых эта версия приложения не знает. Они переживают любую правку. */
    val other: Map<String, JsonElement>
}

/** Материал: фото, видео, звук или другой файл. */
data class ItemCard(
    override val id: String,
    override val rev: Int = 1,
    override val at: OffsetDateTime,
    val name: String,
    val type: ItemType = ItemType.FILE,
    val mime: String = "application/octet-stream",
    val size: Long = 0,
    val parts: Int = 1,

    /** По сколько открытых байтов в каждой части, кроме последней. */
    val part: Long = PART_SIZE,

    /** Когда снято или создано. */
    val created: OffsetDateTime,

    /** Когда материал добавили в архив. От правок не меняется. У карточек первой версии приложения этого поля нет. */
    val added: OffsetDateTime? = null,

    /** Номер категории. Пустой, если материал ни в одной не лежит. */
    val category: String = "",
    val comment: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val seconds: Double = 0.0,

    /** Отпечаток оригинала с ключом архива: по нему видны повторы, а без ключа он ничего не говорит. */
    val print: String = "",

    /** Сколько байт занимает миниатюра. */
    val thumb: Int = 0,
    override val other: Map<String, JsonElement> = emptyMap(),
) : Card {
    /** Пока карточку первой версии не правили, материал добавили тогда же, когда её записали. */
    val addedAt: OffsetDateTime get() = added ?: at

    /** Текстовое сообщение, а не файл. */
    val isNote: Boolean get() = mime == NOTE_MIME

    companion object {
        /** Текстовое сообщение — это материал особого вида. Программы до версии 1.4 видят обычный файл с комментарием. */
        const val NOTE_MIME = "text/x-mediasafe-note"
        const val NOTE_NAME = "Сообщение.txt"

        /** Длиннее сообщения не бывают, как и в самом Telegram. */
        const val LONGEST_NOTE = 4096

        /** Делит длинный текст на сообщения. Знак, который занимает две буквы, пополам не режется. */
        fun partsOf(text: String): List<String> {
            val parts = mutableListOf<String>()
            var from = 0
            while (from < text.length) {
                var to = minOf(from + LONGEST_NOTE, text.length)
                if (to < text.length && text[to - 1].isHighSurrogate()) to--
                parts += text.substring(from, to)
                from = to
            }
            return parts
        }

        /** Предел, при котором архив работает и без Telegram Premium. */
        const val PART_SIZE = 1_992_294_400L
    }
}

/** Категория внутри группы. */
data class CategoryCard(
    override val id: String,
    override val rev: Int = 1,
    override val at: OffsetDateTime,
    val name: String,
    val order: Int = 0,

    /** Эмодзи на кружке категории. */
    val icon: String = "",

    /** Сколько байт занимает картинка категории. Она лежит в карточке там же, где у материала миниатюра. */
    val thumb: Int = 0,

    /** Категорию удалили. Её материалы остаются в архиве без категории. */
    val gone: Boolean = false,
    override val other: Map<String, JsonElement> = emptyMap(),
) : Card

/** Запасная группа архива: в неё копируется каждый файл на случай, если в основной что-то удалят случайно. */
data class ReserveCard(
    override val id: String = ONLY,
    override val rev: Int = 1,
    override val at: OffsetDateTime,
    val chat: Long,

    /** Страховку отключили. */
    val gone: Boolean = false,
    override val other: Map<String, JsonElement> = emptyMap(),
) : Card {
    companion object {
        /** Запасная группа у архива одна, поэтому и номер у карточки всегда этот. */
        const val ONLY = "reserve"
    }
}

/** Запись и чтение карточек как JSON. Имена полей общие с программой для Windows. */
object CardJson {
    private val time: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSXXX")
    private val itemFields = setOf("kind", "id", "rev", "at", "name", "type", "mime", "size", "parts", "part", "created", "added", "category", "comment", "width", "height", "seconds", "print", "thumb")
    private val categoryFields = setOf("kind", "id", "rev", "at", "name", "order", "icon", "thumb", "gone")
    private val reserveFields = setOf("kind", "id", "rev", "at", "chat", "gone")

    fun write(card: Card): JsonObject = buildJsonObject {
        put("kind", when (card) { is ItemCard -> "item"; is CategoryCard -> "category"; is ReserveCard -> "reserve" })
        put("id", card.id)
        put("rev", card.rev)
        put("at", time.format(card.at))
        when (card) {
            is ItemCard -> {
                put("name", card.name)
                put("type", card.type.label)
                put("mime", card.mime)
                put("size", card.size)
                put("parts", card.parts)
                put("part", card.part)
                put("created", time.format(card.created))
                card.added?.let { put("added", time.format(it)) }
                put("category", card.category)
                put("comment", card.comment)
                put("width", card.width)
                put("height", card.height)
                put("seconds", card.seconds)
                put("print", card.print)
                put("thumb", card.thumb)
            }
            is CategoryCard -> {
                put("name", card.name)
                put("order", card.order)
                if (card.icon.isNotEmpty()) put("icon", card.icon)
                put("thumb", card.thumb)
                put("gone", card.gone)
            }
            is ReserveCard -> {
                put("chat", card.chat)
                put("gone", card.gone)
            }
        }
        card.other.forEach { (name, value) -> put(name, value) }
    }

    /** Null, если карточка не такая, какие понимает эта версия. */
    fun read(json: JsonObject): Card? = try {
        when (json.text("kind")) {
            "item" -> ItemCard(
                id = json.text("id")!!, rev = json.number("rev").toInt(), at = moment(json.text("at")!!), name = json.text("name")!!,
                type = ItemType.of(json.text("type").orEmpty()), mime = json.text("mime") ?: "application/octet-stream", size = json.number("size"),
                parts = json.number("parts").toInt().coerceIn(1, 10_000), part = json.number("part").takeIf { it > 0 } ?: ItemCard.PART_SIZE,
                created = moment(json.text("created")!!), added = json.text("added")?.let(::moment), category = json.text("category").orEmpty(), comment = json.text("comment").orEmpty(),
                width = json.number("width").toInt(), height = json.number("height").toInt(), seconds = (json["seconds"] as? JsonPrimitive)?.doubleOrNull ?: 0.0,
                print = json.text("print").orEmpty(), thumb = json.number("thumb").toInt(), other = json.filterKeys { it !in itemFields },
            )
            "category" -> CategoryCard(
                id = json.text("id")!!, rev = json.number("rev").toInt(), at = moment(json.text("at")!!), name = json.text("name")!!,
                order = json.number("order").toInt(), icon = json.text("icon").orEmpty(), thumb = json.number("thumb").toInt(), gone = json.flag("gone"), other = json.filterKeys { it !in categoryFields },
            )
            "reserve" -> ReserveCard(
                id = json.text("id")!!, rev = json.number("rev").toInt(), at = moment(json.text("at")!!), chat = json.number("chat"), gone = json.flag("gone"), other = json.filterKeys { it !in reserveFields },
            )
            else -> null
        }
    } catch (_: NullPointerException) {
        null
    } catch (_: DateTimeException) {
        null
    }

    private fun moment(text: String): OffsetDateTime = OffsetDateTime.parse(text)
    private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.flag(name: String) = (this[name] as? JsonPrimitive)?.booleanOrNull ?: false
    private fun JsonObject.number(name: String) = (this[name] as? JsonPrimitive)?.let { it.longOrNull ?: it.intOrNull?.toLong() } ?: 0L
}

/** Карточка как файл: длина записи, запись, миниатюра и нули до круглого размера, а поверх всего шифр. */
object CardFile {
    /** Размер кратен этому числу, чтобы по нему нельзя было отличить короткий комментарий от длинного. */
    private const val BLOCK = 16 * 1024

    /** Больше карточек не бывает. Предел не даёт подсунуть вместо неё огромный файл. */
    const val LARGEST = 1 shl 20

    class Opened(val card: Card, val thumb: ByteArray)

    fun pack(card: Card, thumb: ByteArray, name: DocName, key: ByteArray): ByteArray {
        val whole = when (card) {
            is ItemCard -> card.copy(thumb = thumb.size)
            is CategoryCard -> card.copy(thumb = thumb.size)
            is ReserveCard -> card
        }
        val json = CardJson.write(whole).toString().toByteArray()
        val size = 4 + json.size + thumb.size
        require(Sealed.sealedLength((size + BLOCK).toLong()) <= LARGEST) { "Карточка слишком большая" }
        val plain = ByteBuffer.allocate((size + BLOCK - 1) / BLOCK * BLOCK).putInt(json.size).put(json).put(thumb)
        return Sealed.seal(plain.array(), key, name.bound())
    }

    /**
     * Null, если карточка не такая, какие понимает эта версия.
     * @throws SealBrokenException карточка испорчена или зашифрована другим ключом.
     */
    fun unpack(data: ByteArray, name: DocName, key: ByteArray): Opened? {
        if (data.size > LARGEST) throw SealBrokenException()
        val plain = ByteBuffer.wrap(Sealed.open(data, key, name.bound()))
        if (plain.remaining() < 4) return null
        val length = plain.getInt()
        if (length < 0 || length > plain.remaining()) return null
        val json = ByteArray(length).also(plain::get)
        val card = try {
            CardJson.read(Json.parseToJsonElement(String(json)) as? JsonObject ?: return null)
        } catch (_: IllegalArgumentException) {
            null
        } ?: return null
        val size = when (card) {
            is ItemCard -> card.thumb
            is CategoryCard -> card.thumb
            is ReserveCard -> 0
        }
        return Opened(card, if (size in 1..plain.remaining()) ByteArray(size).also(plain::get) else ByteArray(0))
    }
}

/** Точнее миллисекунд карточка время не хранит, поэтому и в памяти оно такое же. */
fun Instant.here(): OffsetDateTime = truncatedTo(ChronoUnit.MILLIS).atZone(ZoneId.systemDefault()).toOffsetDateTime()
