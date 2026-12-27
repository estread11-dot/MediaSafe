package com.mediasafe.app.work

import com.mediasafe.app.crypto.KeyPurpose
import com.mediasafe.app.crypto.SealBrokenException
import com.mediasafe.app.storage.ArchiveLock
import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.telegram.Depot
import com.mediasafe.app.telegram.Refusal
import com.mediasafe.app.telegram.StoredFile
import com.mediasafe.app.telegram.TdError
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.CardFile
import com.mediasafe.app.vault.Catalog
import com.mediasafe.app.vault.DocName
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** Как идёт чтение архива. */
data class SyncView(val busy: Boolean = false, val left: Int = 0)

/**
 * Держит каталог в согласии с группой: читает новые карточки, а на новом устройстве восстанавливает по ним
 * весь архив. Сами материалы при этом не скачиваются.
 */
class Synchronizer(private val catalog: Catalog, private val lock: ArchiveLock, private val depot: Depot, private val cache: Cache, private val noted: () -> Unit) {
    private val unread = ConcurrentHashMap<Long, Set<String>>()

    /** Карточки, которые этим ключом не открылись: их записал кто-то с другим архивом, или они испорчены. */
    private val foreign: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Материалы, которые пользователь удалил, и их файлы. Ни запоздалая весть об отправке, ни правка с другого
     * устройства не должны их вернуть.
     */
    private val buried: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Лишние копии файлов: группа и сообщение, а значение — имя файла. */
    private val doubles = ConcurrentHashMap<Pair<Long, Long>, String>()

    /** Удаления в выбранных группах, о которых стало известно при запертом архиве. */
    private val missed = ConcurrentHashMap<Long, Set<Long>>()
    /** В группу всё-таки пришли файлы материала, который пользователь уже удалил. */
    var returned: (Long, List<Long>) -> Unit = { _, _ -> }

    /** Из группы стёрли оригиналы: скорее всего, материалы удалили на другом устройстве. */
    var originalsGone: (Long, Set<String>) -> Unit = { _, _ -> }
    private val turn = Mutex()
    private val _view = MutableStateFlow(SyncView())
    val view: StateFlow<SyncView> = _view.asStateFlow()
    val unreadable: Int get() = foreign.size

    init {
        depot.onArrived { chat, file -> note(chat, listOf(file)) }
        depot.onVanished(::forget)
    }

    /** Архив сейчас запрут. Какие группы выбраны, надо знать и после этого: в них могут что-то удалить. */
    fun rest() {
        missed.clear()
        catalog.all.forEach { missed[it.chatId] = emptySet() }
    }

    /** Этот материал со всеми его файлами удалил сам пользователь. */
    fun bury(item: String, names: Collection<String>) {
        buried += names
        buried += item
    }

    /** Архив заперли: всё, что о нём помнили, забываем. */
    fun close() {
        unread.clear()
        foreign.clear()
        _view.value = SyncView()
    }

    /** Лишние копии этих файлов. */
    fun doublesOf(chatId: Long, names: Set<String>): List<Long> = doubles.filter { (place, name) -> place.first == chatId && name in names }.map { it.key.second }

    /** Файл удалённого материала: возвращать его нельзя. */
    fun isBuried(name: String) = name in buried

    /** Файлы появились в группе: их отправило это приложение или другое устройство. */
    fun note(chatId: Long, files: List<StoredFile>, during: Int? = null) {
        val (dead, alive) = files.partition { it.name.toString() in buried }
        if (dead.isNotEmpty()) returned(chatId, dead.map { it.messageId })
        val known = catalog.find(chatId)?.files
        if (alive.isEmpty() || known == null) return
        // Два устройства могли вернуть из запасной группы одно и то же. Каждое считает настоящей копию, которая пришла
        // раньше, а о второй помнит, чтобы при удалении материала не осталось и её.
        for (file in alive) known[file.name.toString()]?.takeIf { it != file.messageId }?.let { twin -> doubles[chatId to maxOf(twin, file.messageId)] = file.name.toString() }
        catalog.change(chatId, during) { archive ->
            archive.copy(files = archive.files + alive.associate { file -> file.name.toString().let { it to minOf(archive.files[it] ?: file.messageId, file.messageId) } })
        }
        val cards = alive.filter { it.name.isCard }.map { it.name.toString() }
        if (cards.isEmpty()) return
        unread.merge(chatId, cards.toSet()) { known, fresh -> known + fresh }
        noted()
    }

    /** Сообщения удалили из группы, возможно, с другого устройства. */
    private fun forget(chatId: Long, messages: Collection<Long>) {
        if (catalog.find(chatId) == null) {
            // Об остальных чатах помнить незачем.
            missed.computeIfPresent(chatId) { _, known -> known + messages }
            return
        }
        val gone = messages.toSet()
        var lost = emptySet<String>()
        catalog.change(chatId) { archive -> archive.without(archive.files.filterValues { it in gone }.keys.also { lost = it }) }
        tell(chatId, lost)
    }

    private fun tell(chatId: Long, lost: Set<String>) {
        val originals = lost.mapNotNull(DocName::parse).filter { !it.isCard }.mapTo(HashSet()) { it.id }
        if (originals.isNotEmpty()) originalsGone(chatId, originals)
    }

    private fun Archive.without(lost: Set<String>): Archive = if (lost.isEmpty()) this else copy(
        files = files - lost,
        items = items.filterValues { it.file !in lost },
        categories = categories.filterValues { it.file !in lost },
    )

    /**
     * Догоняет группу: сначала новое, потом то, до чего ещё не дошли.
     *
     * @param whole просмотреть всю группу и заметить, что из неё удалили, пока приложение не работало.
     * @return ложь, если архив за это время запирали. Тогда просмотренное забыто, и начинать надо сначала.
     */
    suspend fun sync(chatId: Long, whole: Boolean): Boolean {
        turn.withLock {
            val session = catalog.session
            val before = catalog.find(chatId) ?: return true
            _view.value = SyncView(busy = true, left = _view.value.left)
            val seen = HashSet<String>()
            val arrived = HashMap<String, Instant>()
            val places = HashMap<String, StoredFile>()
            val extra = ArrayList<Long>()
            var newest = 0L
            var from = 0L
            while (true) {
                val page = depot.page(chatId, from)
                // Страница, пришедшая после блокировки, никуда не попала. Считать группу просмотренной нельзя.
                if (catalog.state.value == null || catalog.session != session) return false
                newest = maxOf(newest, page.newest)
                for (file in page.files) {
                    val name = file.name.toString()
                    seen += name
                    if (!file.name.isCard && file.name.part == 0) arrived[file.name.id] = file.date
                    // Лишнюю копию при удалении материала никто бы не вспомнил, поэтому остаётся одна: та, что пришла раньше.
                    val twin = places[name]
                    if (twin != null && twin.size == file.size) extra += maxOf(twin.messageId, file.messageId)
                    if (twin == null || file.messageId < twin.messageId) places[name] = file
                }
                note(chatId, page.files.filter { it.name.toString() !in before.files }, session)
                if (page.next == 0L) break
                val oldest = page.files.minOfOrNull { it.messageId } ?: page.next
                from = page.next
                // Дошли до знакомого места. Если дальше всё уже просмотрено, на этом можно закончить.
                if (!whole && before.isComplete && oldest <= before.newest) break
            }
            var lost = emptySet<String>()
            catalog.change(chatId, session) { known ->
                lost = if (whole || !before.isComplete) before.files.filterTo(HashMap()) { (name, message) -> name !in seen && known.files[name] == message }.keys else emptySet()
                // Прежнее сообщение могли удалить, а файл вернулся уже в новом.
                val moved = if (whole || !before.isComplete) places.filter { (name, file) -> known.files[name].let { it != null && it != file.messageId } }.mapValues { it.value.messageId } else emptyMap()
                known.without(lost).let { it.copy(files = it.files + moved, newest = maxOf(it.newest, newest), isComplete = true) }.dated(arrived)
            }
            tell(chatId, lost)
            if (catalog.state.value == null || catalog.session != session) return false
            if (extra.isNotEmpty()) {
                depot.delete(chatId, extra)
                extra.forEach { doubles -= chatId to it }
            }
            remind(chatId)
        }
        readCards()
        return true
    }

    /** Карточки, которые известны по именам, но не прочитаны: чтение могло оборваться. */
    private fun remind(chatId: Long) {
        val archive = catalog.find(chatId) ?: return
        val read = HashSet(archive.old.keys)
        archive.items.values.mapTo(read) { it.file }
        archive.categories.values.mapTo(read) { it.file }
        archive.reserve?.let { read += it.file }
        unread[chatId] = archive.files.keys.filterTo(HashSet()) { it.endsWith(DocName.CARD_KIND) && it !in read && it !in foreign }
    }

    /**
     * Вспоминает то, что случилось при запертом архиве: что из групп удалили и что стоит в очереди. Приложение
     * могло и закрыться раньше, чем записало каталог.
     */
    fun recall(outbox: Outbox) {
        missed.toMap().forEach { (chatId, messages) -> forget(chatId, messages) }
        missed.clear()
        val key = lock.lease() ?: return
        try {
            for (shipment in outbox.items) for (file in shipment.files) {
                val name = DocName.parse(file.name)?.takeIf { it.isCard } ?: continue
                val data = outbox.find(name)?.readBytes() ?: continue
                CardFile.unpack(data, name, key.of(KeyPurpose.CARD))?.let { opened -> catalog.change(shipment.chatId) { it.with(opened.card, file.name) } }
            }
        } catch (e: IOException) {
            ErrorLog.write("Карточка из очереди", e)
        } finally {
            key.erase()
        }
    }

    /** Скачивает и открывает непрочитанные карточки. Каталог меняется сразу на целую порцию: так быстрее. */
    suspend fun readCards() = turn.withLock {
        var trouble: TdError? = null
        try {
            for (chatId in unread.keys.toList()) for (portion in unread[chatId].orEmpty().chunked(AT_ONCE)) {
                _view.value = SyncView(busy = true, left = unread.values.sumOf { it.size })
                val read = coroutineScope { portion.map { async { it to attempt(chatId, it) } }.awaitAll() }
                if (lock.key() == null) return@withLock
                read.firstNotNullOfOrNull { (it.second as? Reading.Failed)?.reason }?.let { trouble = it }
                val messages = catalog.find(chatId)?.files.orEmpty()
                // Пока карточки читались, материал могли удалить, и вернуть его они не должны.
                fun isBuried(file: String, result: Reading) = file in buried || result is Reading.Card && result.opened.card.id in buried
                catalog.change(chatId) { archive ->
                    val alive = read.filter { !isBuried(it.first, it.second) }
                    // Незнакомую карточку помним по имени, чтобы не скачивать её каждый раз.
                    val unknown = alive.filter { it.second is Reading.Unknown }.map { it.first }
                    archive.with(alive.mapNotNull { (file, result) -> (result as? Reading.Card)?.let { it.opened.card to file } }).let { if (unknown.isEmpty()) it else it.copy(old = it.old + unknown.associateWith { "" }) }
                }
                val dead = read.filter { isBuried(it.first, it.second) }.map { it.first }
                if (dead.isNotEmpty()) {
                    // По этим именам страховка узнает, что и её копии не нужны.
                    buried += dead
                    catalog.change(chatId) { it.copy(files = it.files - dead.toSet()) }
                    returned(chatId, dead.mapNotNull { messages[it] })
                }
                foreign += read.filter { it.second is Reading.Broken }.map { it.first }
                unread.computeIfPresent(chatId) { _, names -> names - read.filter { it.second !is Reading.Failed }.map { it.first }.toSet() }
            }
            trouble?.let { throw it }
        } finally {
            _view.value = SyncView(left = unread.values.sumOf { it.size })
        }
    }

    private sealed interface Reading {
        class Card(val opened: CardFile.Opened) : Reading
        data object Unknown : Reading
        data object Broken : Reading

        /** Сообщение уже удалили, или на месте карточки лежит что-то огромное. */
        data object Gone : Reading

        /** Сейчас не скачалась. К ней вернёмся позже. */
        class Failed(val reason: TdError) : Reading
    }

    /** Одна упрямая карточка не должна мешать остальным. Но если пропала сама связь, продолжать незачем. */
    private suspend fun attempt(chatId: Long, file: String): Reading = try {
        open(chatId, file)
    } catch (e: TdError) {
        if (e.code == 0 || Refusal.of(e).reason == Refusal.Reason.REJECTED) Reading.Failed(e) else throw e
    }

    private suspend fun open(chatId: Long, file: String): Reading {
        val name = DocName.parse(file)!!
        val data = fetch(chatId, name) ?: return Reading.Gone
        val key = lock.lease() ?: return Reading.Gone
        return try {
            CardFile.unpack(data, name, key.of(KeyPurpose.CARD))?.let { Reading.Card(it) } ?: Reading.Unknown
        } catch (_: SealBrokenException) {
            cache.discard(name, 0)
            Reading.Broken
        } finally {
            key.erase()
        }
    }

    /** Миниатюра материала. Пустая, если её нет. */
    suspend fun thumbOf(chatId: Long, file: String): ByteArray = (open(chatId, file) as? Reading.Card)?.opened?.thumb ?: ByteArray(0)

    /** Карточка из кеша или из Telegram. Null, если сообщения с ней уже нет. */
    private suspend fun fetch(chatId: Long, name: DocName): ByteArray? {
        cache.read(name)?.let { return it }
        val message = catalog.find(chatId)?.files?.get(name.toString()) ?: return null
        depot.hold(chatId, message)
        return try {
            val size = depot.sizeOf(chatId, message)
            if (size !in 1..CardFile.LARGEST) null else depot.read(chatId, message, 0, size.toInt()).also { cache.write(name, it) }
        } catch (e: TdError) {
            if (e.code == 404) null else throw e
        } finally {
            withContext(NonCancellable) { depot.release(chatId, message) }
        }
    }

    private companion object {
        const val AT_ONCE = 8
    }
}
