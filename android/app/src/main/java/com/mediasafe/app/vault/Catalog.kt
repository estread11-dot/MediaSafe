package com.mediasafe.app.vault

import com.mediasafe.app.crypto.ArchiveKey
import com.mediasafe.app.crypto.KeyPurpose
import com.mediasafe.app.crypto.SealBrokenException
import com.mediasafe.app.crypto.Sealed
import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.storage.SafeFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Карточка и файл, из которого она прочитана. */
data class Held<T : Card>(val card: T, val file: String) {
    /** Действует правка с большим номером, потом более поздняя, а если и время совпало — с большим именем. */
    fun beats(other: Held<T>): Boolean = when {
        card.rev != other.card.rev -> card.rev > other.card.rev
        !card.at.isEqual(other.card.at) -> card.at.isAfter(other.card.at)
        else -> file > other.file
    }
}

/** Закрытая группа или канал, где лежит архив, и всё, что о нём известно. */
data class Archive(
    val chatId: Long,
    val title: String,
    val isChannel: Boolean = false,

    /** Логотип группы из Telegram, JPEG в base64. Пустой, если его нет. */
    val face: String = "",

    /** По этой метке видно, что логотип сменили. */
    val faceKey: String = "",

    /** Материалы по их номерам. */
    val items: Map<String, Held<ItemCard>> = emptyMap(),
    val categories: Map<String, Held<CategoryCard>> = emptyMap(),

    /** Файлы архива, которые есть в группе: имя и номер сообщения. */
    val files: Map<String, Long> = emptyMap(),

    /**
     * Прочитанные карточки, которые больше ни на что не влияют, и чьи они: прежние правки помнят номер
     * материала или категории, а у записей незнакомого вида он пустой.
     */
    val old: Map<String, String> = emptyMap(),

    /** Запасная группа, если она есть. */
    val reserve: Held<ReserveCard>? = null,

    /** Что лежит в запасной группе: имя файла и номер сообщения. */
    val copies: Map<String, Long> = emptyMap(),

    /** Самое новое из просмотренных сообщений. */
    val newest: Long = 0,

    /** Группа просмотрена до самого начала. */
    val isComplete: Boolean = false,
) {
    val liveCategories: List<CategoryCard> by lazy {
        categories.values.map { it.card }.filter { !it.gone }.sortedWith(compareBy<CategoryCard> { it.order }.thenBy { it.name.lowercase() })
    }

    /**
     * Номер запасной группы, ноль — страховки нет. Сама запасная группа тоже хранит карточку о себе, и если
     * открыть её как обычную, запасной для самой себя она не считается.
     */
    val reserveId: Long get() = reserve?.card?.takeIf { !it.gone && it.chat != chatId }?.chat ?: 0

    /** Номер категории материала. Пустой, если её удалили или карточка категории ещё не пришла. */
    fun categoryOf(item: ItemCard): String = if (categories[item.category]?.card?.gone == false) item.category else ""

    /** Все части оригинала на месте, его можно открыть. */
    fun hasOriginal(item: ItemCard): Boolean = (0 until item.parts).all { DocName.data(item.id, it).toString() in files }

    /**
     * Первая версия приложения не записывала день добавления, а после правки его уже не узнать. Зато он известен
     * самому Telegram: в этот день пришла первая часть оригинала.
     */
    fun dated(arrived: Map<String, Instant>): Archive {
        val fixes = items.filter { (id, held) -> held.card.added == null && held.card.rev > 1 && id in arrived }
        return if (fixes.isEmpty()) this else copy(items = items + fixes.mapValues { (id, held) -> held.copy(card = held.card.copy(added = arrived.getValue(id).here())) })
    }

    /** Учитывает карточки, если они новее известных. */
    fun with(cards: List<Pair<Card, String>>): Archive {
        if (cards.isEmpty()) return this
        val items = HashMap(items)
        val categories = HashMap(categories)
        val reserves = HashMap<String, Held<ReserveCard>>().apply { reserve?.let { put(it.card.id, it) } }
        val old = HashMap(old)
        for ((card, file) in cards) when (card) {
            is ItemCard -> settle(items, card, file, old)
            is CategoryCard -> settle(categories, card, file, old)
            is ReserveCard -> settle(reserves, card, file, old)
        }
        val next = copy(items = items, categories = categories, reserve = reserves[ReserveCard.ONLY], old = old)
        // Запасная группа могла смениться. Что лежит в новой, ещё неизвестно, а номера сообщений из прежней к ней не подходят.
        return if (next.reserveId == reserveId) next else next.copy(copies = emptyMap())
    }

    fun with(card: Card, file: String) = with(listOf(card to file))

    private fun <T : Card> settle(known: HashMap<String, Held<T>>, card: T, file: String, old: HashMap<String, String>) {
        val before = known[card.id]
        val fresh = Held(card, file)
        when {
            before == null -> known[card.id] = fresh
            before.file == file -> Unit
            fresh.beats(before) -> {
                known[card.id] = fresh
                old[before.file] = card.id
            }
            else -> old[file] = card.id
        }
    }
}

/**
 * Каталог всех архивов. В памяти он есть, только пока архив открыт, а на диске всегда зашифрован.
 * Потерять его не страшно: он восстанавливается по карточкам из Telegram.
 */
class Catalog(private val file: File) {
    private val _state = MutableStateFlow<List<Archive>?>(null)
    private var key: ByteArray? = null
    private var saved: List<Archive>? = null

    /** Который раз каталог открыт. Долгая работа узнаёт по этому номеру, что её начало уже забыто. */
    @Volatile
    var session = 0
        private set

    /** Архивы в том порядке, в котором их выбрал пользователь. Null, пока архив заперт. */
    val state: StateFlow<List<Archive>?> = _state.asStateFlow()

    val all: List<Archive> get() = _state.value.orEmpty()

    fun find(chatId: Long): Archive? = all.firstOrNull { it.chatId == chatId }

    @Synchronized
    fun open(archive: ArchiveKey) {
        key = archive.of(KeyPurpose.CATALOG)
        saved = read(key!!)
        session++
        _state.value = saved
    }

    /** Забывает всё, что держал в памяти. Помешать этому не может ничто, даже полная память. */
    @Synchronized
    fun close() {
        try {
            save()
        } catch (e: Exception) {
            // Каталог восстановится по карточкам, а оставить его открытым нельзя.
            ErrorLog.write("Каталог", e)
        }
        key?.fill(0)
        key = null
        saved = null
        _state.value = null
    }

    fun add(archive: Archive) = _state.update { known -> if (known == null || known.any { it.chatId == archive.chatId }) known else known + archive }

    /** Убирает архив из приложения. Сообщения в Telegram остаются. */
    fun remove(chatId: Long) = _state.update { known -> known?.filter { it.chatId != chatId } }

    /** Архив переехал в другую группу. Место в списке у него прежнее. */
    fun move(chatId: Long, next: Archive) = _state.update { known -> known?.filter { it.chatId != next.chatId }?.map { if (it.chatId == chatId) next else it } }

    /** @param during номер открытия, для которого правка имеет смысл. Если каталог с тех пор закрывали, правка пропускается. */
    fun change(chatId: Long, during: Int? = null, change: (Archive) -> Archive) = _state.update { known ->
        if (during != null && during != session) known else known?.map { if (it.chatId == chatId) change(it) else it }
    }

    /** Записывает каталог на диск, если он изменился. */
    @Synchronized
    fun save() {
        val sealing = key ?: return
        val now = _state.value ?: return
        if (now === saved) return
        val packed = ByteArrayOutputStream()
        GZIPOutputStream(packed).use { it.write(CatalogJson.write(now).toString().toByteArray()) }
        SafeFile.write(file, Sealed.seal(packed.toByteArray(), sealing, BOUND))
        saved = now
    }

    private fun read(key: ByteArray): List<Archive> {
        val data = SafeFile.read(file) ?: return emptyList()
        return try {
            val text = GZIPInputStream(ByteArrayInputStream(Sealed.open(data, key, BOUND))).use { String(it.readBytes()) }
            CatalogJson.read(Json.parseToJsonElement(text).jsonArray)
        } catch (e: IOException) {
            // Испорченный каталог начинается заново.
            if (e !is SealBrokenException) ErrorLog.write("Каталог", e)
            emptyList()
        } catch (e: IllegalArgumentException) {
            ErrorLog.write("Каталог", e)
            emptyList()
        }
    }

    private companion object {
        val BOUND = "mediasafe/v1/catalog".toByteArray()
    }
}

private object CatalogJson {
    fun write(archives: List<Archive>): JsonArray = buildJsonArray {
        for (archive in archives) addJsonObject {
            put("chat", archive.chatId)
            put("title", archive.title)
            put("channel", archive.isChannel)
            put("face", archive.face)
            put("faceKey", archive.faceKey)
            put("newest", archive.newest)
            put("complete", archive.isComplete)
            putJsonObject("cards") {
                archive.items.values.forEach { put(it.file, CardJson.write(it.card)) }
                archive.categories.values.forEach { put(it.file, CardJson.write(it.card)) }
                archive.reserve?.let { put(it.file, CardJson.write(it.card)) }
            }
            putJsonObject("files") { archive.files.forEach { (name, message) -> put(name, message) } }
            putJsonObject("copies") { archive.copies.forEach { (name, message) -> put(name, message) } }
            putJsonObject("old") { archive.old.forEach { (file, id) -> put(file, id) } }
        }
    }

    fun read(json: JsonArray): List<Archive> = json.map { element ->
        val archive = element.jsonObject
        fun number(name: String) = archive.getValue(name).jsonPrimitive.long
        fun flag(name: String) = archive.getValue(name).jsonPrimitive.boolean
        fun text(name: String) = archive[name]?.jsonPrimitive?.content.orEmpty()
        Archive(
            chatId = number("chat"), title = archive.getValue("title").jsonPrimitive.content, isChannel = flag("channel"), face = text("face"), faceKey = text("faceKey"), newest = number("newest"), isComplete = flag("complete"),
            files = archive.getValue("files").jsonObject.mapValues { (it.value as JsonPrimitive).long },
            copies = archive["copies"]?.jsonObject.orEmpty().mapValues { (it.value as JsonPrimitive).long },
        ).with(archive.getValue("cards").jsonObject.mapNotNull { (file, card) -> CardJson.read(card as JsonObject)?.let { it to file } })
            .let { read -> read.copy(old = read.old + archive.getValue("old").jsonObject.mapValues { it.value.jsonPrimitive.content }) }
    }
}
