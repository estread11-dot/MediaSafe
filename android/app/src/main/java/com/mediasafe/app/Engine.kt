package com.mediasafe.app

import com.mediasafe.app.crypto.Link
import com.mediasafe.app.crypto.LinkInfo
import com.mediasafe.app.crypto.LinkedGroup
import com.mediasafe.app.crypto.PasswordCost
import com.mediasafe.app.crypto.Reader
import com.mediasafe.app.storage.ArchiveLock
import com.mediasafe.app.storage.DeviceCipher
import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.storage.LockState
import com.mediasafe.app.storage.OptionsStore
import com.mediasafe.app.storage.SecretStore
import com.mediasafe.app.papers.PaperStore
import com.mediasafe.app.papers.Wallpapers
import com.mediasafe.app.telegram.Account
import com.mediasafe.app.telegram.Backgrounds
import com.mediasafe.app.telegram.ChatInfo
import com.mediasafe.app.telegram.Chats
import com.mediasafe.app.telegram.Depot
import com.mediasafe.app.telegram.DeviceInfo
import com.mediasafe.app.telegram.Refusal
import com.mediasafe.app.telegram.SignIn
import com.mediasafe.app.telegram.TdClient
import com.mediasafe.app.telegram.TdError
import com.mediasafe.app.telegram.TdTransport
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.Catalog
import com.mediasafe.app.vault.CategoryCard
import com.mediasafe.app.vault.DocName
import com.mediasafe.app.vault.ItemCard
import com.mediasafe.app.vault.ReserveCard
import com.mediasafe.app.vault.here
import com.mediasafe.app.work.Cache
import com.mediasafe.app.work.Drafts
import com.mediasafe.app.work.Facts
import com.mediasafe.app.work.Importer
import com.mediasafe.app.work.Ledger
import com.mediasafe.app.work.Originals
import com.mediasafe.app.work.Outbox
import com.mediasafe.app.work.Packer
import com.mediasafe.app.work.Reserve
import com.mediasafe.app.work.Shipment
import com.mediasafe.app.work.Source
import com.mediasafe.app.work.Synchronizer
import com.mediasafe.app.work.Trusted
import com.mediasafe.app.work.Twins
import com.mediasafe.app.work.Typed
import com.mediasafe.app.work.Uploader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.Base64

/** Всё приложение без экранов: замок, каталог, отправка и чтение архива. */
class Engine(
    home: File,
    transport: TdTransport,

    /** Для очереди и ключей Telegram. */
    cipher: DeviceCipher,

    /** Отдельный шифр для файла с ключом архива: с остальным его ничто не связывает. */
    keyCipher: DeviceCipher,
    device: DeviceInfo,
    probe: suspend (Source) -> Facts,
    val scope: CoroutineScope,
    private val now: () -> Instant = Instant::now,
    partSize: Long = ItemCard.PART_SIZE,
    cost: PasswordCost = PasswordCost.USUAL,
    haste: Int = 1,
) {
    private val looking = Channel<Unit>(Channel.CONFLATED)
    private val _places = MutableStateFlow<Map<Long, ChatInfo?>>(emptyMap())
    private var started = false

    /** Выбранные в прошлый раз файлы уже вспомнили. */
    @Volatile
    private var resumed = false

    /** Когда каждую группу просматривали целиком, секунды с 1970 года. */
    private val checkedAt = HashMap<Long, Long>()

    init {
        ErrorLog.open(File(home, "errors.log"))
    }

    val options = OptionsStore(File(home, "settings.json"))
    val secrets = SecretStore(File(home, "secrets.bin"), cipher)
    val lock = ArchiveLock(File(home, "key.bin"), File(home, "finger.bin"), keyCipher, cost)
    val catalog = Catalog(File(home, "catalog.bin"))
    val cache = Cache(File(home, "cache")) { options.state.value.cacheLimit }
    val outbox = Outbox(File(home, "queue"), cipher)
    val td = TdClient(transport)
    val account = Account(td, secrets, File(home, "account"), device, scope, now)
    val chats = Chats(td)
    val depot = Depot(td, account, chats, scope)
    val uploader = Uploader(outbox, account, depot, cache, now)
    val synchronizer = Synchronizer(catalog, lock, depot, cache, ::look)

    /** Страховка от случайного удаления. */
    val reserve = Reserve(catalog, account, chats, depot, synchronizer, now, haste)
    val twins = Twins(catalog, outbox, account, depot)
    val packer = Packer(lock, outbox, catalog, cache, twins, account::serverNow, partSize)
    val originals = Originals(lock, catalog, outbox, cache, depot, scope)
    /** Видео, которые лежат в приложении без шифрования, потому что им доверяют. */
    val trusted = Trusted(File(home, "opened"), File(home, "trusted.bin"), cipher, lock, catalog, originals, cache)
    val importer = Importer(lock, packer, twins, outbox, Ledger(File(home, "import.bin")), probe, scope)
    val drafts = Drafts(File(home, "drafts"), lock, packer)
    val typed = Typed(File(home, "typed.bin"), lock)

    /** Фон ленты. Свои картинки шифруются тем же ключом телефона, что и очередь. */
    val papers = Wallpapers(options, PaperStore(File(home, "papers"), cipher), Backgrounds(td, depot, account, scope))

    /** Что известно о группах по последней сверке. Null вместо сведений — пользователя в группе больше нет. */
    val places: StateFlow<Map<Long, ChatInfo?>> = _places.asStateFlow()

    /** Запускает всё, что работает без экранов. Повторные вызовы ничего не делают. */
    @Synchronized
    fun start() {
        if (started) return
        started = true
        uploader.onPosted { chat, file ->
            synchronizer.note(chat, listOf(file))
            twins.note(file)
            reserve.note(chat, file)
        }
        synchronizer.originalsGone = ::dropEdits
        synchronizer.returned = { chat, messages ->
            scope.launch {
                attempt {
                    depot.delete(chat, messages)
                    true
                }
            }
        }
        chats.onAutoDelete { chat, seconds -> _places.update { known -> known[chat]?.let { known + (chat to it.copy(autoDelete = seconds)) } ?: known } }
        chats.onLook { chat -> if (catalog.find(chat) != null) scope.launch { attempt { meet(chat).let { true } } } }
        account.start()
        scope.launch { lock.state.collect(::onLock) }
        scope.launch { uploader.run() }
        scope.launch { outbox.state.collect { uploader.wake() } }
        scope.launch { account.state.collect { wakeAll() } }
        scope.launch { account.online.collect { wakeAll() } }
        scope.launch { options.state.drop(1).collect { cache.trim() } }
        scope.launch { follow() }
        scope.launch { reserve.run() }
        scope.launch { trusted.run() }
        // Сразу после запуска каталог может быть неполным: материалы из очереди узнаются, когда он дочитается.
        scope.launch { catalog.state.collect { trusted.wake() } }
        scope.launch { keepSaved() }
    }

    private fun wakeAll() {
        uploader.wake()
        reserve.wake()
        look()
    }

    /** Каталог живёт в памяти, только пока архив открыт. */
    private fun onLock(state: LockState) {
        val key = lock.lease()
        if (state == LockState.OPEN && key != null) {
            catalog.open(key)
            drafts.open()
            synchronizer.recall(outbox)
            resumed = false
        } else {
            if (catalog.state.value != null) synchronizer.rest()
            catalog.close()
            drafts.close()
            synchronizer.close()
            reserve.close()
        }
        key?.erase()
        look()
    }

    /** Видео для плеера: открытый файл, если ему доверяют, а иначе расшифровка по ходу дела. */
    fun play(chatId: Long, item: ItemCard): Reader = trusted.open(item) ?: originals.open(chatId, item)

    /** Посмотреть группы прямо сейчас. */
    fun look() {
        looking.trySend(Unit)
    }

    /** Код, по которому подключится другой телефон. Null, если пароль архива не подошёл. */
    suspend fun link(password: String): String? {
        if (!lock.isRight(password)) return null
        val keys = secrets.current()
        val phone = (account.state.value as? SignIn.Ready)?.phone.orEmpty()
        return lock.link(LinkInfo(keys.apiId, keys.apiHash, phone, catalog.all.map { LinkedGroup(it.chatId, it.title, it.isChannel) }), password)
    }

    /**
     * Подключается по коду с другого устройства: принимает ключ архива, запоминает группы и начинает вход в Telegram.
     * Ложь, если на этом телефоне уже есть другой архив.
     *
     * @param password пароль от кода. Он становится и паролем архива на этом телефоне.
     */
    suspend fun join(link: Link, password: String): Boolean {
        if (!lock.adopt(link.key, password)) return false
        catalog.state.first { it != null }
        link.info.groups.forEach { catalog.add(Archive(it.id, it.title, it.isChannel)) }
        save()
        options.update { it.copy(keySaved = true) }
        if (account.state.value is SignIn.Ready) look() else account.useKeys(link.info.apiId, link.info.apiHash, link.info.phone)
        return true
    }

    /** Добавляет группу в приложение. Читается она с этой минуты, не раньше. */
    fun connect(chat: ChatInfo) {
        _places.update { it + (chat.id to chat) }
        catalog.add(Archive(chat.id, chat.title, chat.isChannel))
        save()
        look()
    }

    /**
     * Меняет название, категорию, комментарий или дату. Оригинал заново не отправляется.
     * @throws TdError прежнюю карточку не удалось прочитать, а вместе с ней пропала бы миниатюра.
     */
    suspend fun edit(chatId: Long, id: String, change: (ItemCard) -> ItemCard) {
        val held = catalog.find(chatId)?.items?.get(id) ?: return
        val thumb = if (held.card.thumb == 0) ByteArray(0) else synchronizer.thumbOf(chatId, held.file)
        if (thumb.size != held.card.thumb) throw TdError(0, "Карточка не читается")
        // Пока карточка скачивалась, её могли исправить на другом устройстве.
        val card = catalog.find(chatId)?.items?.get(id)?.card ?: held.card
        val next = change(card)
        if (next != card) packer.send(chatId, next, thumb)
    }

    /** Отправляет текстовое сообщение. В Telegram, как и всё остальное, попадает только шифр. Длинное делится на несколько. */
    fun write(chatId: Long, category: String, text: String): List<ItemCard> = ItemCard.partsOf(text).map { packer.write(chatId, category, it) }

    /**
     * Новая категория. Пустая категория тоже видна на всех устройствах.
     *
     * @param icon эмодзи на её кружке, если его выбрали.
     * @param picture своя картинка, JPEG.
     */
    fun addCategory(chatId: Long, name: String, icon: String = "", picture: ByteArray = ByteArray(0)): String {
        val order = catalog.find(chatId)?.liveCategories?.maxOfOrNull { it.order }?.plus(1) ?: 0
        val card = CategoryCard(DocName.newId(), at = account.serverNow().here(), name = name, order = order, icon = icon)
        packer.send(chatId, card, picture)
        return card.id
    }

    /**
     * @param picture новая картинка категории. Null — оставить прежнюю.
     * @throws TdError прежнюю карточку не удалось прочитать, а вместе с ней пропала бы картинка.
     */
    suspend fun changeCategory(chatId: Long, id: String, picture: ByteArray? = null, change: (CategoryCard) -> CategoryCard) {
        val held = catalog.find(chatId)?.categories?.get(id) ?: return
        val shown = picture ?: if (held.card.thumb == 0) ByteArray(0) else synchronizer.thumbOf(chatId, held.file)
        if (picture == null && shown.size != held.card.thumb) throw TdError(0, "Карточка не читается")
        val card = catalog.find(chatId)?.categories?.get(id)?.card ?: held.card
        val next = change(card)
        if (next != card || picture != null) packer.send(chatId, next, shown)
    }

    /** Узнаёт название и логотип группы. Они хранятся в каталоге, поэтому видны и без связи. Null — группы больше нет. */
    private suspend fun meet(chatId: Long): ChatInfo? {
        val info = chats.find(chatId)
        _places.update { it + (chatId to info) }
        val archive = catalog.find(chatId)
        if (info == null || archive == null) return info
        catalog.change(chatId) { if (it.title == info.title) it else it.copy(title = info.title) }
        if (archive.faceKey == info.photoKey) return info
        val picture = if (info.photoFile == 0L) "" else Base64.getEncoder().encodeToString(depot.download(info.photoFile))
        catalog.change(chatId) { it.copy(face = picture, faceKey = info.photoKey) }
        return info
    }

    /**
     * Страховка от случайного удаления: заводит запасную закрытую группу. Дальше в неё копируется каждый файл.
     * О запасной группе знают все устройства с этим архивом.
     */
    suspend fun insure(chatId: Long) {
        val archive = catalog.find(chatId) ?: return
        if (archive.reserveId != 0L && !reserve.viewOf(chatId).isLost) return
        val spare = chats.createReserve(archive.title)
        catalog.change(chatId) { it.copy(copies = emptyMap()) }
        packer.send(chatId, ReserveCard(at = account.serverNow().here(), chat = spare.id))
        reserve.begin(chatId)
    }

    /** Отключает страховку. Сама запасная группа остаётся в Telegram. */
    fun uninsure(chatId: Long) {
        val archive = catalog.find(chatId) ?: return
        if (archive.reserveId != 0L) packer.send(chatId, archive.reserve!!.card.copy(gone = true))
    }

    /** Материалы, которых в запасной группе ещё нет: вместе с основной они пропали бы. */
    fun notCopied(chatId: Long): List<ItemCard> {
        val archive = catalog.find(chatId)?.takeIf { it.reserveId != 0L } ?: return emptyList()
        val queued = outbox.items.filter { it.chatId == chatId }.flatMapTo(HashSet()) { shipment -> shipment.files.map { it.name } }
        return archive.items.values.map { it.card }.filter { card -> (0 until card.parts).map { DocName.data(card.id, it).toString() }.any { it !in archive.copies && it !in queued } }
    }

    /**
     * Группу удалили целиком. Архив переезжает в запасную: она становится основной, а для неё заводится новая
     * запасная. Ничего не скачивается и не загружается.
     * @return номер новой основной группы.
     * @throws TdError запасной группы тоже нет, или нет связи.
     */
    suspend fun rescue(chatId: Long): Long {
        val spare = catalog.find(chatId)?.reserveId ?: 0
        if (spare == 0L) return chatId
        val isThere = reserve.look(chatId)
        val archive = catalog.find(chatId)
        if (!isThere || archive == null) throw TdError(400, "Chat not found")
        chats.promote(spare, archive.title)
        importer.move(chatId, spare)
        outbox.move(chatId, spare)
        trusted.move(chatId, spare)
        // Прежняя группа не принимала файлы, и отправка сделала перерыв. В новую можно сразу.
        uploader.retry()
        val queued = outbox.items.filter { it.chatId == spare }.flatMapTo(HashSet()) { shipment -> shipment.files.map { it.name } }
        fun isKept(file: String) = file in archive.copies || file in queued
        // Последние карточки могли не успеть скопироваться, хотя сами материалы уже там. Такие отправим заново.
        val late = (archive.items.values.filter { held -> !isKept(held.file) && (0 until held.card.parts).all { isKept(DocName.data(held.card.id, it).toString()) } } +
            archive.categories.values.filter { held -> !isKept(held.file) && !held.card.gone }).map { held ->
            held.card to try {
                synchronizer.thumbOf(chatId, held.file)
            } catch (_: TdError) {
                // Без миниатюры материал всё равно откроется, а вот без карточки его не найти.
                ByteArray(0)
            }
        }
        catalog.move(
            chatId,
            archive.copy(
                // У запасной группы логотипа нет, поэтому остаётся прежний, пока ей не поставят свой.
                chatId = spare, faceKey = "", files = archive.copies, copies = emptyMap(), reserve = null, newest = 0, isComplete = false,
                // Прежние карточки прочитаются снова: среди них могут быть те, что теперь действуют.
                old = emptyMap(),
                items = archive.items.filterValues { isKept(it.file) }, categories = archive.categories.filterValues { isKept(it.file) },
            ),
        )
        late.forEach { (card, picture) -> packer.send(spare, card, picture) }
        _places.update { it - chatId }
        save()
        meet(spare)
        look()
        // Другое устройство могло восстановить этот архив раньше. Тогда новая запасная группа у него уже есть.
        synchronizer.sync(spare, whole = true)
        insure(spare)
        return spare
    }

    /**
     * Стирает материал из Telegram вместе со всеми его карточками. Вернуть его будет нельзя.
     * @throws TdError удалить не получилось. Материал тогда остаётся на месте целиком.
     */
    suspend fun erase(chatId: Long, item: ItemCard) {
        val archive = catalog.find(chatId) ?: return
        val names = (0 until item.parts).mapTo(HashSet()) { DocName.data(item.id, it).toString() }
        archive.items[item.id]?.let { names += it.file }
        // Прежние карточки помнят старые названия, поэтому стираем и их.
        archive.old.filterValues { it == item.id }.keys.let(names::addAll)
        val waiting = outbox.items.filter { it.chatId == chatId && it.about == item.id }
        waiting.forEach { shipment -> shipment.files.mapTo(names) { it.name } }
        // О частях недогруженного видео, которые уже ушли, знает только очередь.
        fun messagesOf(shipments: List<Shipment>) = shipments.flatMap { it.files }.map { it.messageId }.filter { it != 0L }
        val messages = (names.mapNotNull { archive.files[it] } + messagesOf(waiting)).toMutableSet()
        // Часть могла и дойти, а ответ об этом потеряться. Тогда её надо поискать в самой группе.
        val tried = waiting.flatMap { shipment -> shipment.files.filter { it.tried && it.messageId == 0L }.map { DocName.parse(it.name)!! to Instant.ofEpochMilli(shipment.created) } }
        if ((messages.isNotEmpty() || tried.isNotEmpty() || archive.reserveId != 0L) && !account.online.value) throw TdError(0, "Нет связи")
        for ((name, created) in tried) depot.find(chatId, name, created)?.let { messages += it.messageId }
        reserve.forget(chatId, names) {
            messages += synchronizer.doublesOf(chatId, names)
            if (messages.isNotEmpty()) depot.delete(chatId, messages)
            // С этой минуты всё, что ещё придёт в группу от этого материала, стирается само.
            synchronizer.bury(item.id, names)
        }
        // Пока удаляли, с другого устройства могла прийти правка. Её карточка тоже не нужна.
        catalog.find(chatId)?.let { fresh ->
            names += fresh.old.filterValues { it == item.id }.keys
            fresh.items[item.id]?.let { names += it.file }
            synchronizer.bury(item.id, names)
        }
        // Пока удаляли, могло уйти что-то ещё. То, что уходит прямо сейчас, остановит сама отправка.
        val left = messagesOf(waiting.mapNotNull { outbox.remove(it.id) })
        val arrived = catalog.find(chatId)?.files ?: archive.files
        val late = (left + names.mapNotNull { arrived[it] }).toSet() - messages
        names.mapNotNull(DocName::parse).forEach(cache::forget)
        trusted.forget { it.id == item.id }
        catalog.change(chatId) { it.copy(items = it.items - item.id, files = it.files - names, old = it.old - names) }
        if (late.isNotEmpty()) depot.delete(chatId, late)
    }

    /** Материал удалили на другом устройстве. Правка, которая здесь ещё ждёт отправки, вернула бы его пустым. */
    private fun dropEdits(chatId: Long, items: Set<String>) {
        val edits = outbox.items.filter { shipment -> shipment.chatId == chatId && shipment.about in items && shipment.files.all { DocName.parse(it.name)?.isCard == true } }
        if (edits.isEmpty()) return
        edits.forEach { outbox.remove(it.id) }
        catalog.change(chatId) { archive -> archive.copy(items = archive.items - edits.map { it.about }.toSet()) }
    }

    /** Пока архив открыт и есть связь, следит за выбранными группами. Остальные чаты не читает. */
    private suspend fun follow() {
        val met = HashSet<Long>()
        var last = Instant.EPOCH
        var rung = true
        var papered = false
        while (true) {
            if (catalog.state.value == null) {
                met.clear()
            } else if (account.state.value is SignIn.Ready && account.online.value) {
                val moment = now()
                val due = moment.epochSecond - last.epochSecond > LOOK_EVERY
                for (archive in catalog.all) if (due || archive.chatId !in met) {
                    // Беда с одной группой не должна мешать остальным.
                    if (attempt { visit(archive, moment.epochSecond) }) met += archive.chatId
                }
                if (due) last = moment
                attempt {
                    synchronizer.readCards()
                    true
                }
                attempt { resume(met.isNotEmpty()) }
                // Обои важны меньше всего, поэтому они последние.
                if (!papered) papered = attempt {
                    if (papers.isEmpty) papers.refresh()
                    true
                }
            } else {
                // Связи давно нет, и ждать её с шифрованием незачем.
                attempt { resume(!rung) }
            }
            rung = withTimeoutOrNull(30_000) { looking.receive() } != null
        }
    }

    /**
     * Продолжает добавлять файлы, на которых приложение закрыли. Сначала полезно посмотреть в группы: часть этих
     * файлов могла в них уже попасть.
     */
    private fun resume(ready: Boolean): Boolean {
        if (!ready || resumed || catalog.state.value == null) return false
        resumed = true
        importer.resume()
        return true
    }

    /** Ложь, если просмотреть группу до конца не вышло. */
    private suspend fun visit(archive: Archive, moment: Long): Boolean {
        val chatId = archive.chatId
        // Без логотипа жить можно, поэтому беда с ним не мешает остальному.
        val info = try {
            meet(chatId)
        } catch (e: TdError) {
            if (Refusal.isConnection(e)) throw e
            chats.find(chatId)
        }
        if (info == null) return true
        val whole = moment - (checkedAt[chatId] ?: options.state.value.checkedAt) > if (archive.files.size < SMALL_ARCHIVE) CHECK_SMALL_EVERY else CHECK_EVERY
        if (!synchronizer.sync(chatId, whole)) return false
        if (!whole) return true
        checkedAt[chatId] = moment
        // После перезапуска отсчёт пойдёт от группы, которую не проверяли дольше всех.
        val oldest = catalog.all.minOfOrNull { checkedAt[it.chatId] ?: 0 } ?: 0
        if (oldest > options.state.value.checkedAt) options.update { it.copy(checkedAt = oldest) }
        return true
    }

    private suspend fun attempt(work: suspend () -> Boolean): Boolean = try {
        work()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (e !is TdError || !Refusal.isConnection(e)) ErrorLog.write("Чтение архива", e)
        false
    }

    private suspend fun keepSaved() {
        var pause = SAVE_EVERY
        while (true) {
            delay(pause)
            val start = System.nanoTime()
            save()
            // Каталог в тысячи материалов пишется небыстро. Терять в нём нечего, так что можно и пореже.
            pause = maxOf(SAVE_EVERY, (System.nanoTime() - start) / 1_000_000 * 20)
        }
    }

    private fun save() = try {
        catalog.save()
    } catch (e: IOException) {
        // Каталог восстановится по карточкам, поэтому это не беда.
        ErrorLog.write("Каталог", e)
    }

    private companion object {
        const val SAVE_EVERY = 2000L
        const val LOOK_EVERY = 600L

        /** Как часто просматривать всю группу целиком, чтобы заметить удалённое на других устройствах. */
        const val CHECK_EVERY = 24 * 3600L
        const val CHECK_SMALL_EVERY = 3600L

        /** В группе с таким числом файлов это несколько секунд. */
        const val SMALL_ARCHIVE = 3000
    }
}
