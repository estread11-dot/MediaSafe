package com.mediasafe.app.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.util.LruCache
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mediasafe.app.App
import com.mediasafe.app.BuildConfig
import com.mediasafe.app.media.PhotoUnreadableException
import com.mediasafe.app.media.Photos
import com.mediasafe.app.media.Song
import com.mediasafe.app.media.UriSource
import com.mediasafe.app.papers.Painted
import com.mediasafe.app.papers.PaperView
import com.mediasafe.app.storage.LockState
import com.mediasafe.app.storage.Section
import com.mediasafe.app.storage.Theme
import com.mediasafe.app.telegram.ChatInfo
import com.mediasafe.app.telegram.TdError
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.CategoryCard
import com.mediasafe.app.vault.Held
import com.mediasafe.app.vault.ItemCard
import com.mediasafe.app.vault.ItemType
import com.mediasafe.app.work.Draft
import com.mediasafe.app.work.ImportJob
import com.mediasafe.app.work.ImportSummary
import com.mediasafe.app.work.Originals
import com.mediasafe.app.work.Release
import com.mediasafe.app.work.SealedItem
import com.mediasafe.app.work.Shipment
import com.mediasafe.app.work.UploadView
import java.io.IOException
import java.io.OutputStream
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

sealed interface Screen {
    data object Home : Screen

    /** Материалы группы. Категория null — все сразу. Если выбран раздел, видны только материалы этого вида. */
    data class Shelf(val chatId: Long, val category: String?, val section: Section = Section.ALL) : Screen

    /** Сведения о группе или категории. */
    data class Info(val chatId: Long, val category: String?) : Screen
    data object Camera : Screen
    data object Settings : Screen

    /** Страница настроек. */
    data class Options(val page: OptionsPage) : Screen
    data object Papers : Screen
}

/** Окошко поверх экрана. */
sealed interface Dialog {
    /** [refused] вызывается, когда ответили [dismiss] или просто закрыли окошко. */
    class Question(val title: String, val text: String, val accept: String, val danger: Boolean = false, val dismiss: String = "Отмена", val refused: () -> Unit = {}, val work: suspend () -> Unit) : Dialog {
        var isAgreed = false
    }

    /** [seen] вызывается, когда окошко закрыл сам пользователь, а не замок. */
    class Info(val title: String, val text: String, val seen: () -> Unit = {}) : Dialog

    /** Новая категория или правка прежней. [save] получает название, эмодзи и картинку: null — картинку не меняли. */
    class Category(val chatId: Long, val before: Held<CategoryCard>?, val taken: List<String>, val save: suspend (String, String, ByteArray?) -> Unit) : Dialog
    class Calendar(val tiles: List<Tile>, val start: LocalDate) : Dialog
    data object Insurance : Dialog
    data object Player : Dialog
    class Edit(val tile: Tile) : Dialog
    class Move(val tiles: List<Tile>) : Dialog
    class Import(val files: List<UriSource>, val chatId: Long, val category: String) : Dialog
    data object Picker : Dialog
    data object Privacy : Dialog
    data object Recovery : Dialog

    /** Код, по которому подключится другой телефон. */
    data object Link : Dialog
    data object Password : Dialog

    /** Новая версия: что в ней нового и установка. */
    class Update(val release: Release) : Dialog
    class Saving(val job: Job) : Dialog
}

/** Что открыто в просмотрщике. [from] — с какого места продолжить видео, миллисекунды. */
class Viewing(val tiles: List<Tile>, val start: Int, val from: Long = 0)

/** Состояние одного материала. */
sealed interface Fate {
    data object Stored : Fate
    data object Waiting : Fate
    class Sending(val fraction: Float) : Fate
    data object Refused : Fate

    /** Карточка есть, а самого файла в группе нет: его ещё шлёт другое устройство, или файл удалили. */
    data object Missing : Fate
}

class AppModel(application: Application) : AndroidViewModel(application) {
    val app = application as App
    val engine = app.engine

    val screens = mutableStateListOf<Screen>(Screen.Home)
    val dialogs = mutableStateListOf<Dialog>()
    var viewing by mutableStateOf<Viewing?>(null)
    var search by mutableStateOf<String?>(null)
    val picked = mutableStateMapOf<String, Tile>()

    /** Вкладка над списком чатов. */
    var section by mutableStateOf(Section.ALL)

    /** Набранные, но не отправленные сообщения: у каждого чата своё. */
    val drafts = mutableStateMapOf<String, String>()

    /** Куда ленте надо перейти. Она сама забудет об этом, когда перейдёт. */
    var leap by mutableStateOf<Leap?>(null)

    /** Где остановились в ленте, пока её закрывают сведения или обои. */
    var anchor: Anchor? = null

    /** Список чатов и настройки тоже остаются там, где их пролистали. */
    var chatsPlace by mutableStateOf(LazyListState())
    var settingsPlace by mutableStateOf(ScrollState(0))
    val videos = FeedVideos(this)

    /** Нарисованный фон ленты: для какого он размера и из чего. */
    class Backdrop(val view: PaperView, val size: IntSize, val painted: Painted)

    var painted by mutableStateOf<Backdrop?>(null)

    /** Короткая надпись внизу экрана. */
    var notice by mutableStateOf("")

    /** Куда складывает камера. Запоминается, пока приложение открыто. */
    var cameraShelf by mutableStateOf<Pair<Long, String>?>(null)
    var cameraNote by mutableStateOf("")

    /** Первый запуск ещё не закончен: ключ только что создан, и его надо сохранить. */
    var savingKey by mutableStateOf(false)

    /** На планшете снимки крупнее, поэтому и читаются крупнее. */
    private val isLarge = app.resources.configuration.smallestScreenWidthDp >= Feed.TABLET
    private val thumbSide = if (isLarge) 480 else 360
    private val sharpSide = if (isLarge) 1600 else 1080

    private val thumbs = object : LruCache<String, ImageBitmap>(48 shl 20) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }

    /** Крупные снимки для ленты. Их немного: каждый занимает в памяти мегабайты. */
    private val sharp = object : LruCache<String, ImageBitmap>(72 shl 20) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }
    private val loading = Semaphore(6)
    private val sharpening = Semaphore(2)

    /** Черновики прочитаны: пока это не так, сохранять их рано, пустота затёрла бы прежние. */
    private var typing = false

    init {
        viewModelScope.launch {
            engine.lock.state.collect { if (it != LockState.OPEN) forget() }
        }
        viewModelScope.launch {
            engine.catalog.state.map { it != null }.distinctUntilChanged().collect { open ->
                if (!open) return@collect
                drafts.putAll(withContext(Dispatchers.IO) { engine.typed.load() })
                typing = true
                // Из приложения вышли раньше, чем решили, что делать с открытыми видео.
                if (engine.trusted.isLeft) askAboutLeft()
            }
        }
        viewModelScope.launch {
            snapshotFlow { drafts.toMap() }.collectLatest { texts ->
                delay(400)
                if (typing) withContext(Dispatchers.IO) { engine.typed.save(texts) }
            }
        }
        engine.reserve.restored = { chatId, count ->
            viewModelScope.launch { engine.catalog.find(chatId)?.let { notice = "Из группы «${it.title}» в самом Telegram удалили ${Words.items(count)}. Всё вернулось из запасной группы." } }
        }
        app.music.trouble = { song, reason -> if (engine.catalog.state.value != null) notice = "«${song.item.name}»: ${Messages.of(reason)}" }
        viewModelScope.launch {
            // Итог мог прийти, пока архив был заперт. Тогда он ждёт, чтобы его увидели.
            combine(engine.importer.report, engine.catalog.state) { report, archives -> report.takeIf { archives != null } }.distinctUntilChanged().collect { if (it != null) report(it) }
        }
    }

    /** Архив заперли: на экране и в памяти ничего расшифрованного остаться не должно. */
    private fun forget() {
        viewing = null
        videos.forget()
        leap = null
        anchor = null
        chatsPlace = LazyListState()
        settingsPlace = ScrollState(0)
        dialogs.clear()
        picked.clear()
        typing = false
        drafts.clear()
        search = null
        notice = ""
        cameraNote = ""
        thumbs.evictAll()
        sharp.evictAll()
        // Фоном мог стоять собственный снимок.
        if (painted?.view?.paper?.mine == true) painted = null
        screens.clear()
        screens += Screen.Home
    }

    // Переходы

    fun open(screen: Screen) {
        picked.clear()
        if (screens.last() != screen) screens += screen
    }

    /** Куда снимать. Если открыты «Все», остаётся категория, в которую снимали в прошлый раз. */
    fun aim(chatId: Long, category: String?) {
        val live = engine.catalog.find(chatId)?.liveCategories?.map { it.id }.orEmpty()
        val id = category ?: cameraShelf?.takeIf { it.first == chatId }?.second ?: engine.options.state.value.lastCategory
        cameraShelf = chatId to id.takeIf { it in live }.orEmpty()
        engine.options.update { it.copy(lastCategory = id) }
    }

    /** Вкладка запоминается вместе с экраном: вернувшись из камеры, человек увидит ту же. */
    fun turnTo(category: String?) = turn { it.copy(category = category) }

    /** Оставляет в чате материалы одного вида. */
    fun turnTo(section: Section) = turn { it.copy(section = section) }

    private fun turn(change: (Screen.Shelf) -> Screen.Shelf) {
        (screens.last() as? Screen.Shelf)?.let { screens[screens.lastIndex] = change(it) }
    }

    /** Из сведений обратно в чат, где останутся только материалы этого вида. */
    fun show(chatId: Long, category: String?, section: Section) {
        while (screens.last() is Screen.Info || screens.last() is Screen.Shelf) screens.removeAt(screens.lastIndex)
        screens += Screen.Shelf(chatId, category, section)
    }

    /** К списку чатов, откуда бы ни пришли. */
    fun home() {
        picked.clear()
        while (screens.size > 1) screens.removeAt(screens.lastIndex)
    }

    /** Ложь, если возвращаться некуда. */
    fun back(): Boolean {
        when {
            picked.isNotEmpty() -> picked.clear()
            search != null -> search = null
            screens.size > 1 -> screens.removeAt(screens.lastIndex)
            else -> return false
        }
        return true
    }

    fun ask(dialog: Dialog) {
        dialogs += dialog
    }

    fun close(dialog: Dialog) {
        (dialog as? Dialog.Saving)?.job?.cancel()
        dialogs -= dialog
        (dialog as? Dialog.Info)?.seen?.invoke()
        (dialog as? Dialog.Question)?.takeIf { !it.isAgreed }?.refused?.invoke()
    }

    // Миниатюры

    fun thumbNow(file: String): ImageBitmap? = thumbs[file]

    /** Расшифровывает миниатюру только для того, что видно на экране. */
    suspend fun thumb(chatId: Long, file: String, side: Int = thumbSide): ImageBitmap? {
        thumbs[file]?.let { return it }
        return loading.withPermit {
            withContext(Dispatchers.IO) {
                try {
                    val data = engine.synchronizer.thumbOf(chatId, file)
                    if (data.isEmpty()) null else decode(data, side)?.also { if (engine.lock.key() != null) thumbs.put(file, it) }
                } catch (_: TdError) {
                    null
                }
            }
        }
    }

    /** Размытая копия миниатюры. Лежит там же, где они, и вместе с ними забывается. */
    suspend fun blurred(key: String, thumb: ImageBitmap): ImageBitmap = withContext(Dispatchers.Default) {
        Photos.blur(thumb.asAndroidBitmap()).asImageBitmap().also { if (engine.lock.key() != null) thumbs.put(key, it) }
    }

    fun faceKeyOf(archive: Archive) = "face/${archive.chatId}/${archive.faceKey}"

    /** Логотип группы. Null, если его нет. */
    suspend fun face(archive: Archive): ImageBitmap? {
        if (archive.face.isEmpty()) return null
        return thumbNow(faceKeyOf(archive)) ?: withContext(Dispatchers.Default) { decode(Base64.getDecoder().decode(archive.face), 200)?.also { thumbs.put(faceKeyOf(archive), it) } }
    }

    fun sharpNow(tile: Tile): ImageBitmap? = sharp[tile.key]

    /** Снимок для ленты, резче миниатюры. Null, если оригинала на телефоне нет: ради ленты он не скачивается. */
    suspend fun sharp(tile: Tile): ImageBitmap? = sharp[tile.key] ?: if (tile.item.size > LARGEST_SHARP) null else sharpening.withPermit {
        withContext(Dispatchers.IO) {
            try {
                if (!engine.originals.isHere(tile.item)) null
                else engine.originals.open(tile.chatId, tile.item).use { reader -> reader.readAll().let { data -> decode(data, sharpSide).also { data.fill(0) } } }?.also { if (engine.lock.key() != null) sharp.put(tile.key, it) }
            } catch (_: IOException) {
                null
            }
        }
    }

    suspend fun thumb(draft: SealedItem): ImageBitmap? {
        val key = "draft/${draft.item.id}"
        return thumbs[key] ?: withContext(Dispatchers.Default) { if (draft.thumb.isEmpty()) null else decode(draft.thumb, 240)?.also { thumbs.put(key, it) } }
    }

    /** Снятое, но ещё не отправленное: снимок целиком, а от видео только миниатюра. */
    suspend fun draftPicture(draft: SealedItem): ImageBitmap? = withContext(Dispatchers.IO) {
        try {
            if (draft.item.type != ItemType.PHOTO) decode(draft.thumb, 480) else engine.drafts.reader(draft.item).use { reader -> reader.readAll().let { data -> decode(data, 1600).also { data.fill(0) } } }
        } catch (_: IOException) {
            decode(draft.thumb, 480)
        }
    }

    private fun decode(data: ByteArray, side: Int): ImageBitmap? = try {
        Photos.open(data, side).asImageBitmap()
    } catch (_: PhotoUnreadableException) {
        null
    }

    // Материалы

    fun fateOf(tile: Tile, waiting: Map<String, Shipment>, view: UploadView, refused: Set<String>, files: Map<String, Long>): Fate {
        val shipment = waiting[tile.item.id]
        return when {
            shipment == null -> if ((0 until tile.item.parts).all { "${tile.item.id}-$it.msd" in files }) Fate.Stored else Fate.Missing
            view.phase == UploadView.Phase.WORKING && view.current == shipment.id -> Fate.Sending(view.done.toFloat() / maxOf(1, shipment.size))
            shipment.id in refused -> Fate.Refused
            else -> Fate.Waiting
        }
    }

    fun toggle(tile: Tile) {
        if (picked.remove(tile.key) == null) picked[tile.key] = tile
    }

    /** Нажатие: пока что-то выбирают, отмечает, а в остальное время открывает. */
    fun press(tile: Tile, all: List<Tile>) = if (picked.isEmpty()) openTile(tile, all) else toggle(tile)

    // Сообщения

    fun draftKey(chatId: Long, category: String) = "$chatId/$category"

    /** Отправляет набранное. Если не вышло, текст возвращается на место. */
    fun send(chatId: Long, category: String) {
        val key = draftKey(chatId, category)
        val text = drafts.remove(key)?.trim().orEmpty()
        if (text.isEmpty()) return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { engine.write(chatId, category, text) }
            } catch (e: IOException) {
                drafts[key] = text
                notice = Messages.of(e)
            } catch (_: IllegalStateException) {
                // Архив заперли в ту же секунду.
            }
        }
    }

    fun copyText(tiles: List<Tile>) {
        copy(tiles.sortedBy { it.item.addedAt.toInstant() }.joinToString("\n\n") { it.item.comment }, "Текст скопирован.")
        picked.clear()
    }

    /** Кладёт в буфер обмена. На экране Android скопированное не покажет: оно могло быть личным. */
    fun copy(text: String, done: String) {
        val clip = ClipData.newPlainText("", text)
        if (Build.VERSION.SDK_INT >= 33) clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        app.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        notice = done
    }

    /** @param all всё, что рядом: просмотр и музыка пойдут дальше по этому списку. */
    fun openTile(tile: Tile, all: List<Tile>) = when (tile.item.type) {
        ItemType.FILE -> ask(Dialog.Edit(tile))
        ItemType.AUDIO -> listen(tile, all)
        else -> {
            val media = all.filter { it.item.type == ItemType.PHOTO || it.item.type == ItemType.VIDEO }
            viewing = Viewing(media, media.indexOfFirst { it.key == tile.key }.coerceAtLeast(0), videos.placeOf(tile))
        }
    }

    /**
     * Готовит то, что откроют следом: у видео сначала начало, чтобы оно пошло сразу. Потом до конца докачивается то, что
     * смотрят, а за ним и следующее. Всё это тише того, что нужно плееру прямо сейчас.
     */
    suspend fun lookAhead(now: Tile, beside: Tile?, isHungry: () -> Boolean) {
        val options = engine.options.state.value
        fun isAllowed() = engine.options.state.value.let { it.nextAhead && !app.isCostly(it) }
        if (!isAllowed()) return
        delay(LOOK_PAUSE)
        val calm: suspend () -> Unit = {
            // Из дома могли выйти, и теперь сеть мобильная.
            if (!isAllowed()) throw CancellationException()
            while (isHungry()) delay(LOOK_PAUSE)
        }

        // Очень большое видео вытеснило бы из кеша всё остальное. У такого готовится только начало.
        fun fits(tile: Tile) = tile.item.size < options.cacheLimit / 3
        fun isMovie(tile: Tile?) = tile?.item?.type == ItemType.VIDEO && engine.trusted.state.value[tile.item.id]?.ready != true
        try {
            withContext(Dispatchers.IO) {
                if (beside != null && (isMovie(beside) || beside.item.type == ItemType.PHOTO)) engine.originals.warm(beside.chatId, beside.item, Originals.START + 1, calm)
                if (isMovie(now) && fits(now)) engine.originals.warm(now.chatId, now.item, Int.MAX_VALUE, calm)
                if (beside != null && beside.item.type != ItemType.AUDIO && fits(beside) && (isMovie(beside) || beside.item.type == ItemType.PHOTO)) engine.originals.warm(beside.chatId, beside.item, Int.MAX_VALUE, calm)
            }
        } catch (_: TdError) {
            // Не вышло заранее, скачается, когда откроют.
        }
    }

    private fun listen(tile: Tile, all: List<Tile>) {
        if (app.music.view.value?.song?.key == tile.key) return app.music.toggle().let { }
        val songs = all.filter { it.item.type == ItemType.AUDIO }
        try {
            app.music.play(songs.map { Song(it.chatId, it.item) }, songs.indexOfFirst { it.key == tile.key }.coerceAtLeast(0))
        } catch (_: IOException) {
            // Архив заперли в ту же секунду.
        }
    }

    /** Показывает материал в ленте, среди того, что добавили в тот же день. Из сведений о категории возвращаемся в неё же. */
    fun showInFeed(tile: Tile) {
        viewing = null
        search = null
        picked.clear()
        val category = (screens.last() as? Screen.Info)?.takeIf { it.chatId == tile.chatId }?.category
        show(tile.chatId, category?.takeIf { it == engine.catalog.find(tile.chatId)?.categoryOf(tile.item) }, Section.ALL)
        leap = Leap.ToItem(tile.key)
    }

    suspend fun edit(tile: Tile, name: String, category: String, comment: String, created: OffsetDateTime) = withContext(Dispatchers.IO) {
        engine.edit(tile.chatId, tile.item.id) { it.copy(name = name, category = category, comment = comment, created = created) }
    }

    suspend fun move(tiles: List<Tile>, category: String) = withContext(Dispatchers.IO) {
        for (tile in tiles) engine.edit(tile.chatId, tile.item.id) { it.copy(category = category) }
    }

    fun askToDelete(tiles: List<Tile>) = ask(
        Dialog.Question(
            if (tiles.size > 1) "Удалить ${Words.items(tiles.size)} из Telegram?" else if (tiles[0].item.isNote) "Удалить это сообщение?" else "Удалить «${tiles[0].item.name}» из Telegram?",
            "${if (tiles.all { it.item.isNote }) "Зашифрованный текст исчезнет" else "Зашифрованные файлы исчезнут"} из группы и со всех ваших устройств. Вернуть будет нельзя.", "Удалить", danger = true,
        ) {
            withContext(Dispatchers.IO) { tiles.forEach { engine.erase(it.chatId, it.item) } }
            picked.clear()
            viewing?.let { shown ->
                val gone = tiles.map { it.key }.toSet()
                val left = shown.tiles.filter { it.key !in gone }
                viewing = if (left.isEmpty()) null else Viewing(left, shown.start.coerceAtMost(left.lastIndex))
            }
        },
    )

    /** Обычная, расшифрованная копия там, где указал пользователь. Больше нигде приложение открытых файлов не пишет. */
    fun saveCopies(files: List<Pair<ItemCard, () -> OutputStream?>>, chatId: Long, undo: (Int) -> Unit) {
        lateinit var dialog: Dialog.Saving
        val job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            var number = 0
            try {
                withContext(Dispatchers.IO) {
                    for ((item, open) in files) {
                        copy(chatId, item, open() ?: throw IOException("no stream"))
                        number++
                    }
                }
                notice = if (files.size == 1) "Обычная копия сохранена. Она уже не зашифрована." else "Сохранено: ${Words.files(files.size)}. Они уже не зашифрованы."
                picked.clear()
            } catch (e: Exception) {
                // Недописанной копии остаться не должно.
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { undo(number) }
                if (e is CancellationException) throw e
                ask(Dialog.Info("Копия не сохранена", Messages.of(e)))
            } finally {
                dialogs -= dialog
            }
        }
        dialog = Dialog.Saving(job)
        ask(dialog)
        job.start()
    }

    private suspend fun copy(chatId: Long, item: ItemCard, output: OutputStream) {
        val reader = engine.originals.open(chatId, item)
        val context = kotlinx.coroutines.currentCoroutineContext()
        val watch = context[Job]!!.invokeOnCompletion { reader.close() }
        val buffer = ByteArray(1 shl 18)
        try {
            output.use { target ->
                var done = 0L
                while (done < item.size) {
                    context[Job]!!.let { if (!it.isActive) throw CancellationException() }
                    val read = reader.read(done, buffer, 0, buffer.size)
                    target.write(buffer, 0, read)
                    done += read
                }
            }
        } finally {
            buffer.fill(0)
            watch.dispose()
            reader.close()
        }
    }

    // Добавление файлов

    fun chosen(uris: List<Uri>, chatId: Long, category: String) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val files = withContext(Dispatchers.IO) { uris.map { UriSource(app, it) } }
            if (engine.lock.state.value == LockState.OPEN) ask(Dialog.Import(files, chatId, category))
        }
    }

    fun import(files: List<UriSource>, names: List<String>, chatId: Long, category: String, comment: String, created: OffsetDateTime?) {
        viewModelScope.launch(Dispatchers.IO) {
            files.forEach { app.askToKeep(it.uri) }
            engine.importer.add(files.mapIndexed { i, file -> ImportJob(chatId, file, Draft(names[i], category, comment, created), file.uri.toString()) })
        }
    }

    private fun report(summary: ImportSummary) {
        val sure = summary.known.filter { it.second.sure }
        val troubles = summary.failed.map { (job, reason) -> "«${job.draft.name}»: ${Messages.of(reason)}" } +
            summary.known.filter { !it.second.sure }.map { (job, _) -> "«${job.draft.name}»: похоже, уже есть в архиве, но проверить это без связи нельзя." }
        if (troubles.isNotEmpty()) {
            val text = troubles.take(5).joinToString("\n") + if (troubles.size > 5) "\nИ ещё ${troubles.size - 5}." else ""
            return ask(
                Dialog.Info(
                    if (troubles.size == 1) "Файл не добавлен" else "Не добавлено: ${Words.files(troubles.size)}",
                    "$text\n\nИсходные файлы остались на своих местах. Не удаляйте их: в архиве этих файлов нет.", engine.importer::reportSeen,
                ),
            )
        }
        val parts = buildList {
            // Сказать «в архиве» рано: файл ещё уходит, а человек после этих слов стёр бы исходный.
            if (summary.added > 0) add("Зашифровано: ${Words.files(summary.added)}. Когда всё уйдёт в Telegram, полоска «Отправляю» исчезнет")
            if (sure.isNotEmpty()) add(if (sure.size == 1) "«${sure[0].first.draft.name}» уже есть в архиве, второй раз не добавляю" else "Уже были в архиве: ${sure.size}")
        }
        notice = parts.joinToString(". ") + "."
        engine.importer.reportSeen()
    }

    // Обновление

    /** Что сказано в настройках о последней проверке. */
    var updateState by mutableStateOf("У вас версия ${BuildConfig.VERSION_NAME}.")

    fun checkUpdates() {
        updateState = "Проверяю…"
        viewModelScope.launch {
            updateState = try {
                val found = app.updates.check()
                if (found != null) ask(Dialog.Update(found))
                if (found == null) "У вас последняя версия, ${BuildConfig.VERSION_NAME}." else "Вышла версия ${found.number}."
            } catch (e: IOException) {
                explainUpdate(e)
            }
        }
    }

    // Открытые видео

    /** Пора спросить разрешение на уведомления: без него об открытых видео некому напомнить. */
    var wantsNotices by mutableStateOf(false)

    /** «Доверять»: видео скачаются целиком и лягут в приложение без шифрования. В первый раз сначала говорится, что это значит. */
    fun trust(tiles: List<Tile>) = askToTrust(tiles.first().chatId, tiles.map { it.item }, whole = false).also { picked.clear() }

    /** «Доверять всем видео» в группе или категории. */
    fun trustAll(chatId: Long, category: String?) {
        val archive = engine.catalog.find(chatId) ?: return
        askToTrust(chatId, videosOf(archive, category).filter { it.id !in engine.trusted.state.value && (archive.hasOriginal(it) || engine.originals.isHere(it)) }.sortedByDescending { it.addedAt.toInstant() }, whole = true)
    }

    private fun videosOf(archive: Archive, category: String?) = archive.items.values.map { it.card }.filter { it.type == ItemType.VIDEO && (category == null || archive.categoryOf(it) == category) }

    private fun askToTrust(chatId: Long, items: List<ItemCard>, whole: Boolean) {
        val fresh = items.filter { it.type == ItemType.VIDEO && it.id !in engine.trusted.state.value }
        if (fresh.isEmpty()) return
        val (size, free) = Words.size(fresh.sumOf { it.size }) to Words.size(engine.trusted.freeSpace())
        val what = if (whole || fresh.size > 1) "${Words.videos(fresh.size)}, вместе $size" else "Видео занимает $size"
        if (engine.trusted.lacking(fresh) > 0) return ask(Dialog.Info("Не хватает места", "$what, а в телефоне свободно $free."))
        val start = {
            engine.options.update { it.copy(trustExplained = true) }
            engine.trusted.trust(chatId, fresh)
            wantsNotices = true
        }
        if (!whole && engine.options.state.value.trustExplained) return start()
        val several = whole || fresh.size > 1
        val mobile = app.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered
        ask(
            Dialog.Question(
                if (whole) "Доверять всем видео?" else if (several) "Доверять этим видео?" else "Доверять этому видео?",
                (if (several) "$what. В телефоне свободно $free. Они скачаются целиком и лягут внутри приложения без шифрования. Открываться будут сразу, даже без интернета."
                else "Оно скачается целиком ($size) и ляжет внутри приложения без шифрования. Открываться будет сразу, даже без интернета.") +
                    (if (mobile) " Сейчас работает мобильный интернет." else "") +
                    "\n\nВ галерее и файловых менеджерах такого не видно, а без пароля приложение ничего не покажет. Но шифр эти файлы уже не защищает. Когда выйдете из приложения, появится уведомление с кнопкой «Удалить».",
                "Доверять",
            ) { start() },
        )
    }

    /** «Больше не доверять»: открытые файлы стираются сразу, в архиве всё остаётся. */
    fun distrust(tiles: List<Tile>) {
        val ids = tiles.map { it.item.id }.toSet()
        picked.clear()
        viewModelScope.launch {
            engine.trusted.forget { it.id in ids }
            notice = if (ids.size == 1) "Открытый файл удалён. В архиве видео осталось." else "Открытые файлы удалены. В архиве всё осталось."
        }
    }

    /** Стирает открытые видео группы или категории, а если [chatId] null, то все. */
    fun eraseOpened(chatId: Long? = null, category: String? = null) {
        val here = chatId?.let(engine.catalog::find)?.let { videosOf(it, category).map { card -> card.id }.toSet() }
        val victims = engine.trusted.state.value.values.filter { here == null || it.id in here }
        if (victims.isEmpty()) return
        ask(
            Dialog.Question("Удалить открытые видео?", "${Words.videos(victims.size)}, ${Words.size(victims.sumOf { it.size })}. Сотрутся только открытые копии на этом телефоне. В архиве всё останется.", "Удалить") {
                // Пока вопрос был на экране, могло открыться ещё одно видео. Оно тоже из этих.
                if (here == null) engine.trusted.forgetAll() else engine.trusted.forget { it.id in here }
            },
        )
    }

    private fun askAboutLeft() {
        val (count, size) = engine.trusted.onDisk()
        ask(
            Dialog.Question(
                "Удалить открытые видео?", "С прошлого раза в приложении остались без шифрования: ${Words.videos(count)}, ${Words.size(size)}. Сотрутся только эти копии, в архиве всё останется.", "Удалить", dismiss = "Оставить",
                refused = engine.trusted::keep,
            ) { engine.trusted.forgetAll() },
        )
    }

    // Группы и категории

    fun connect(chat: ChatInfo) {
        viewModelScope.launch(Dispatchers.IO) { engine.connect(chat) }
    }

    fun askForCategory(chatId: Long, done: (String) -> Unit = {}) {
        val archive = engine.catalog.find(chatId) ?: return
        ask(Dialog.Category(chatId, null, archive.liveCategories.map { it.name }) { name, icon, picture ->
            val id = engine.addCategory(chatId, name, icon, picture ?: ByteArray(0))
            withContext(Dispatchers.Main) { done(id) }
        })
    }

    fun askToChange(chatId: Long, id: String) {
        val archive = engine.catalog.find(chatId) ?: return
        val held = archive.categories[id]?.takeIf { !it.card.gone } ?: return
        ask(Dialog.Category(chatId, held, archive.liveCategories.map { it.name }) { name, icon, picture -> engine.changeCategory(chatId, id, picture) { it.copy(name = name, icon = icon) } })
    }

    fun askToRemoveCategory(chatId: Long, id: String, name: String) = ask(
        Dialog.Question("Убрать категорию «$name»?", "Сами материалы останутся в архиве, просто без категории.", "Убрать") {
            withContext(Dispatchers.IO) { engine.changeCategory(chatId, id) { it.copy(gone = true) } }
        },
    )

    /** Группу удалили в самом Telegram. Архив переезжает в запасную. */
    fun askToRescue(chatId: Long, title: String) {
        val late = engine.notCopied(chatId)
        val state = if (late.isEmpty()) "Группы больше нет, но в запасной лежит копия каждого файла."
        else "Группы больше нет. Не успели скопироваться, и восстановить их не получится: ${late.take(3).joinToString { "«${it.name}»" }}${if (late.size > 3) " и ещё ${late.size - 3}" else ""}."
        ask(Dialog.Question("Восстановить «$title»?", "$state Запасная станет основной, а для неё заведётся новая запасная. Ничего скачивать не придётся.", "Восстановить") {
            val home = withContext(Dispatchers.IO) { engine.rescue(chatId) }
            for (key in drafts.keys.filter { it.startsWith("$chatId/") }) drafts.remove(key)?.let { drafts[draftKey(home, key.substringAfter('/'))] = it }
            screens.replaceAll { if (it is Screen.Shelf && it.chatId == chatId) it.copy(chatId = home) else if (it is Screen.Info && it.chatId == chatId) it.copy(chatId = home) else it }
        })
    }

    fun askToRemoveGroup(chatId: Long, title: String) = ask(
        Dialog.Question("Убрать «$title» из приложения?", "В Telegram ничего не удалится. Когда добавите эту группу снова, каталог восстановится сам.", "Убрать") {
            if (engine.outbox.items.any { it.chatId == chatId }) throw TdError(400, "В эту группу ещё не всё отправлено. Дождитесь конца отправки")
            engine.catalog.remove(chatId)
        },
    )

    fun setDark(dark: Boolean) = engine.options.update { it.copy(theme = if (dark) Theme.DARK else Theme.LIGHT) }

    /** Человек сам запер архив. Музыка тоже умолкает: пока она играет, ключ от песен лежит в памяти. */
    fun lock() {
        if (typing) engine.typed.save(drafts.toMap())
        app.music.stop()
        // Сначала замок, потом очередь: иначе она успела бы взять новый пропуск.
        engine.lock.lock()
        engine.trusted.hold()
    }

    private companion object {
        /** Крупнее снимок ради ленты в память не читается. */
        const val LARGEST_SHARP = 30L shl 20

        /** Сначала пусть пойдёт то, что открыли, а уж потом скачивается запас. */
        const val LOOK_PAUSE = 700L
    }
}
