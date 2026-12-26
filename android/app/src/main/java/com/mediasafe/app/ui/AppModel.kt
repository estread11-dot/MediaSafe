package com.mediasafe.app.ui

import android.app.Application
import android.net.Uri
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mediasafe.app.App
import com.mediasafe.app.media.PhotoUnreadableException
import com.mediasafe.app.media.Photos
import com.mediasafe.app.media.UriSource
import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.storage.LockState
import com.mediasafe.app.storage.Theme
import com.mediasafe.app.telegram.ChatInfo
import com.mediasafe.app.telegram.TdError
import com.mediasafe.app.vault.ItemCard
import com.mediasafe.app.vault.ItemType
import com.mediasafe.app.work.Draft
import com.mediasafe.app.work.ImportJob
import com.mediasafe.app.work.ImportSummary
import com.mediasafe.app.work.SealedItem
import com.mediasafe.app.work.Shipment
import com.mediasafe.app.work.UploadView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import java.time.OffsetDateTime

sealed interface Screen {
    data object Home : Screen

    /** Материалы группы. Категория null — все сразу. */
    data class Shelf(val chatId: Long, val category: String?) : Screen
    data object Camera : Screen
    data object Settings : Screen
}

/** Окошко поверх экрана. */
sealed interface Dialog {
    class Question(val title: String, val text: String, val accept: String, val danger: Boolean = false, val work: suspend () -> Unit) : Dialog

    /** [seen] вызывается, когда окошко закрыл сам пользователь, а не замок. */
    class Info(val title: String, val text: String, val seen: () -> Unit = {}) : Dialog
    class CategoryName(val title: String, val accept: String, val before: String, val taken: List<String>, val save: (String) -> Unit) : Dialog
    class Edit(val tile: Tile) : Dialog
    class Move(val tiles: List<Tile>) : Dialog
    class Import(val files: List<UriSource>, val chatId: Long, val category: String) : Dialog
    data object Picker : Dialog
    data object Privacy : Dialog
    data object Recovery : Dialog
    data object Password : Dialog
    class Saving(val job: Job) : Dialog
}

/** Что открыто в просмотрщике. */
class Viewing(val tiles: List<Tile>, val start: Int)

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
    val collapsed = mutableStateMapOf<Long, Boolean>()

    /** Короткая надпись внизу экрана. */
    var notice by mutableStateOf("")

    /** Куда складывает камера. Запоминается, пока приложение открыто. */
    var cameraShelf by mutableStateOf<Pair<Long, String>?>(null)
    var cameraNote by mutableStateOf("")

    /** Первый запуск ещё не закончен: ключ только что создан, и его надо сохранить. */
    var savingKey by mutableStateOf(false)

    private val thumbs = object : LruCache<String, ImageBitmap>(48 shl 20) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }
    private val loading = Semaphore(6)

    init {
        viewModelScope.launch {
            engine.lock.state.collect { if (it != LockState.OPEN) forget() }
        }
        viewModelScope.launch {
            // Итог мог прийти, пока архив был заперт. Тогда он ждёт, чтобы его увидели.
            combine(engine.importer.report, engine.catalog.state) { report, archives -> report.takeIf { archives != null } }.distinctUntilChanged().collect { if (it != null) report(it) }
        }
    }

    /** Архив заперли: на экране и в памяти ничего расшифрованного остаться не должно. */
    private fun forget() {
        viewing = null
        dialogs.clear()
        picked.clear()
        search = null
        notice = ""
        cameraNote = ""
        thumbs.evictAll()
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
    fun turnTo(category: String?) {
        (screens.last() as? Screen.Shelf)?.let { screens[screens.lastIndex] = it.copy(category = category) }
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
    }

    // Миниатюры

    fun thumbNow(file: String): ImageBitmap? = thumbs[file]

    /** Расшифровывает миниатюру только для того, что видно на экране. */
    suspend fun thumb(chatId: Long, file: String, side: Int = 360): ImageBitmap? {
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

    fun openTile(tile: Tile, all: List<Tile>) {
        if (tile.item.type == ItemType.FILE) return ask(Dialog.Edit(tile))
        val media = all.filter { it.item.type != ItemType.FILE }
        viewing = Viewing(media, media.indexOfFirst { it.key == tile.key }.coerceAtLeast(0))
    }

    suspend fun edit(tile: Tile, name: String, category: String, comment: String, created: OffsetDateTime) = withContext(Dispatchers.IO) {
        engine.edit(tile.chatId, tile.item.id) { it.copy(name = name, category = category, comment = comment, created = created) }
    }

    suspend fun move(tiles: List<Tile>, category: String) = withContext(Dispatchers.IO) {
        for (tile in tiles) engine.edit(tile.chatId, tile.item.id) { it.copy(category = category) }
    }

    fun askToDelete(tiles: List<Tile>) = ask(
        Dialog.Question(
            if (tiles.size == 1) "Удалить «${tiles[0].item.name}» из Telegram?" else "Удалить ${Words.items(tiles.size)} из Telegram?",
            "Зашифрованные файлы исчезнут из группы и со всех ваших устройств. Вернуть их будет нельзя.", "Удалить", danger = true,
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

    // Группы и категории

    fun connect(chat: ChatInfo) {
        viewModelScope.launch(Dispatchers.IO) { engine.connect(chat) }
    }

    fun askForCategory(chatId: Long, done: (String) -> Unit = {}) {
        val archive = engine.catalog.find(chatId) ?: return
        ask(Dialog.CategoryName("Новая категория", "Создать", "", archive.liveCategories.map { it.name }) { name ->
            guarded { done(engine.addCategory(chatId, name)) }
        })
    }

    fun askToRename(chatId: Long, id: String) {
        val archive = engine.catalog.find(chatId) ?: return
        val card = archive.liveCategories.firstOrNull { it.id == id } ?: return
        ask(Dialog.CategoryName("Переименовать категорию", "Сохранить", card.name, archive.liveCategories.map { it.name }) { name ->
            guarded { engine.changeCategory(chatId, id) { it.copy(name = name) } }
        })
    }

    fun askToRemoveCategory(chatId: Long, id: String, name: String) = ask(
        Dialog.Question("Убрать категорию «$name»?", "Сами материалы останутся в архиве, просто без категории.", "Убрать") {
            withContext(Dispatchers.IO) { engine.changeCategory(chatId, id) { it.copy(gone = true) } }
        },
    )

    fun askToRemoveGroup(chatId: Long, title: String) = ask(
        Dialog.Question("Убрать «$title» из приложения?", "В Telegram ничего не удалится. Когда добавите эту группу снова, каталог восстановится сам.", "Убрать") {
            if (engine.outbox.items.any { it.chatId == chatId }) throw TdError(400, "В эту группу ещё не всё отправлено. Дождитесь конца отправки")
            engine.catalog.remove(chatId)
        },
    )

    private fun guarded(work: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { work() }
            } catch (e: IOException) {
                ErrorLog.write("Категория", e)
                ask(Dialog.Info("Не получилось", Messages.of(e)))
            } catch (e: TdError) {
                ask(Dialog.Info("Не получилось", Messages.of(e)))
            } catch (_: IllegalStateException) {
                // Архив заперли в ту же секунду.
            }
        }
    }

    fun setDark(dark: Boolean) = engine.options.update { it.copy(theme = if (dark) Theme.DARK else Theme.LIGHT) }
    fun lock() = engine.lock.lock()

}
