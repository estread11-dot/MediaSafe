package com.mediasafe.app.ui

import android.content.ActivityNotFoundException
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog as Window
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.mediasafe.app.R
import com.mediasafe.app.media.Kinds
import com.mediasafe.app.media.Photos
import com.mediasafe.app.storage.ArchiveLock
import com.mediasafe.app.telegram.Refusal
import com.mediasafe.app.telegram.TdError
import com.mediasafe.app.upload.Installing
import com.mediasafe.app.upload.NotInstalledException
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.CategoryCard
import com.mediasafe.app.vault.ItemCard
import com.mediasafe.app.work.PageClosedException
import com.mediasafe.app.work.Release
import com.mediasafe.app.work.ReserveView
import com.mediasafe.app.work.UpdateBrokenException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun Dialogs(model: AppModel) {
    for (dialog in model.dialogs.toList()) {
        val close = { model.close(dialog) }
        when (dialog) {
            is Dialog.Question -> Ask(dialog, close)
            is Dialog.Info -> DialogBox(dialog.title, close, { TextAction("Понятно", onClick = close) }) { Note(dialog.text, color = skin.ink) }
            is Dialog.Category -> CategoryBox(model, dialog, close)
            is Dialog.Calendar -> CalendarBox(model, dialog.tiles, dialog.start, close)
            Dialog.Insurance -> InsuranceBox(model, close)
            Dialog.Player -> MusicBox(model, close)
            is Dialog.Edit -> EditBox(model, dialog.tile, close)
            is Dialog.Move -> MoveBox(model, dialog.tiles, close)
            is Dialog.Import -> ImportBox(model, dialog, close)
            Dialog.Picker -> DialogBox("Добавить группу или канал", close) {
                Picker {
                    model.connect(it)
                    close()
                }
            }
            Dialog.Privacy -> DialogBox("Что видит Telegram", close, { TextAction("Понятно", onClick = close) }) { Privacy() }
            Dialog.Recovery -> RecoveryBox(model, close)
            Dialog.Link -> LinkBox(model, close)
            Dialog.Password -> PasswordBox(model, close)
            is Dialog.Update -> UpdateBox(model, dialog.release, close)
            is Dialog.Saving -> DialogBox("Сохраняю обычную копию", close, { TextAction("Отмена", onClick = close) }) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        }
    }
}

/** Окошко поверх экрана. Длинное прокручивается, а кнопки внизу остаются на виду. */
@Composable
fun DialogBox(title: String, close: () -> Unit, buttons: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) = Window(close, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
    Box(Modifier.fillMaxWidth().imePadding().padding(18.dp), Alignment.Center) {
        Column(Modifier.widthIn(max = 460.dp).clip(RoundedCornerShape(16.dp)).background(skin.box)) {
            Text(title, Modifier.padding(22.dp, 20.dp, 22.dp, 10.dp).semantics { heading() }, color = skin.ink, fontSize = 19.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold)
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 22.dp), Arrangement.spacedBy(14.dp), content = content)
            Row(Modifier.fillMaxWidth().padding(10.dp, 8.dp), Arrangement.End) { if (buttons != null) buttons() else TextAction("Закрыть", onClick = close) }
        }
    }
}

/** Дело с ожиданием и понятным отказом. */
private class Doing {
    var busy by mutableStateOf(false)
    var error by mutableStateOf("")

    suspend fun run(work: suspend () -> Unit): Boolean {
        if (busy) return false
        busy = true
        error = ""
        try {
            work()
            return true
        } catch (e: TdError) {
            error = Messages.of(e)
        } catch (e: IOException) {
            error = Messages.of(e)
        } catch (_: IllegalStateException) {
            // Архив заперли, пока окошко было открыто. Оно и так сейчас закроется.
        } finally {
            busy = false
        }
        return false
    }
}

@Composable
private fun Progress(doing: Doing) {
    ErrorText(doing.error)
    if (doing.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
}

@Composable
private fun Ask(question: Dialog.Question, close: () -> Unit) {
    val doing = remember { Doing() }
    val scope = rememberCoroutineScope()
    DialogBox(question.title, { if (!doing.busy) close() }, {
        TextAction(question.dismiss, enabled = !doing.busy, onClick = close)
        TextAction(question.accept, color = if (question.danger) skin.red else skin.link, enabled = !doing.busy) {
            scope.launch {
                if (!doing.run(question.work)) return@launch
                question.isAgreed = true
                close()
            }
        }
    }) {
        Note(question.text, color = skin.ink)
        Progress(doing)
    }
}

private val icons = listOf(
    "🦊", "🐶", "🐱", "🐻", "🐰", "🐦", "🐟", "🐝", "🌲", "🌸", "🍁", "❄", "☀", "🌙", "⭐", "🔥",
    "❤", "🎁", "🎂", "🎉", "🎵", "🎬", "📷", "🎮", "📁", "📄", "📚", "✏", "💼", "🔧", "🏠", "🚗",
    "✈", "⛵", "🏔", "🏖", "⛪", "✝", "🕯", "🌹", "⚽", "🎨", "👶", "👪", "👤", "💰", "🔑", "🔒",
)

/** Название и значок категории. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CategoryBox(model: AppModel, dialog: Dialog.Category, close: () -> Unit) {
    val before = dialog.before?.card
    val doing = remember { Doing() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var name by remember { mutableStateOf(before?.name.orEmpty()) }
    var icon by remember { mutableStateOf(before?.icon.orEmpty()) }
    // Null, пока картинку не трогали. Пустая — картинку убрали.
    var picture by remember { mutableStateOf<ByteArray?>(null) }
    val old by produceState<ImageBitmap?>(null) { value = dialog.before?.takeIf { it.card.thumb > 0 }?.let { model.thumb(dialog.chatId, it.file) } }
    val shown = remember(picture, old) { picture.let { if (it == null) old else if (it.isEmpty()) null else Photos.open(it).asImageBitmap() } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            doing.run {
                picture = withContext(Dispatchers.IO) { Photos.square(context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IOException(), 256) }
                icon = ""
            }
        }
    }
    val save = {
        val wanted = name.trim()
        when {
            wanted.isEmpty() -> doing.error = "Напишите название."
            wanted != before?.name && dialog.taken.any { it.equals(wanted, ignoreCase = true) } -> doing.error = "Категория «$wanted» уже есть."
            else -> scope.launch { if (doing.run { withContext(Dispatchers.IO) { dialog.save(wanted, icon, picture) } }) close() }
        }
        Unit
    }
    DialogBox(if (before == null) "Новая категория" else "Название и значок", { if (!doing.busy) close() }, {
        TextAction("Отмена", enabled = !doing.busy, onClick = close)
        TextAction(if (before == null) "Создать" else "Сохранить", enabled = !doing.busy, onClick = save)
    }) {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Face(colorful(icon).ifEmpty { initialOf(name.ifBlank { "?" }) }, circleOf(before?.id ?: "новая"), 60.dp, shown)
            Field(name, "Название", Modifier.weight(1f), hint = "Например, Лисы", onDone = save) { name = it.take(100) }
        }
        FlowRow(maxItemsInEachRow = 8) {
            for (sign in icons) Box(Modifier.weight(1f).aspectRatio(1f).clip(CircleShape).background(if (icon == sign) skin.accent.copy(alpha = 0.3f) else Color.Transparent).clickable(role = Role.Button) {
                icon = sign
                picture = ByteArray(0)
            }, Alignment.Center) { Text(colorful(sign), fontSize = 23.sp) }
        }
        Row {
            TextAction("Своя картинка") {
                model.app.goingAway()
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
            if (icon.isNotEmpty() || shown != null) TextAction("Просто буква") {
                icon = ""
                picture = ByteArray(0)
            }
        }
        Note("Название и значок тоже шифруются, Telegram их не увидит.")
        Progress(doing)
    }
}

/** Страховка от случайного удаления: у каких групп есть запасная и всё ли в неё скопировано. */
@Composable
private fun InsuranceBox(model: AppModel, close: () -> Unit) {
    val archives by model.engine.catalog.state.collectAsStateWithLifecycle()
    val views by model.engine.reserve.views.collectAsStateWithLifecycle()
    val doing = remember { Doing() }
    val scope = rememberCoroutineScope()
    DialogBox("Страховка от удаления", { if (!doing.busy) close() }) {
        Note("В самом Telegram файлы архива легко удалить случайно, и запретить это нельзя. Но приложение может завести вторую закрытую группу, запасную, и копировать в неё каждый файл.", color = skin.ink)
        Note("Удалили что-то в Telegram, и приложение вернёт это из запасной группы. А то, что вы удалите здесь, исчезнет отовсюду.", color = skin.ink)
        Note("Копии делает сам Telegram, интернет на них не тратится. Запасная группа лежит в архиве чатов, её не трогайте: если удалить обе группы, вернуть ничего не получится.")
        for (archive in archives.orEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
            val view = views[archive.chatId] ?: ReserveView()
            val insured = archive.reserveId != 0L
            val trouble = insured && (view.isLost || view.trouble != null)
            GroupFace(model, archive, 42.dp)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(archive.title, color = skin.ink, fontSize = 15.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(insuranceState(insured, view), color = if (trouble) skin.red else if (insured) skin.green else skin.sub, fontSize = 13.5.sp, lineHeight = 18.sp)
            }
            if (!insured || view.isLost) TextAction(if (insured) "Завести новую" else "Застраховать", enabled = !doing.busy) {
                scope.launch {
                    doing.run {
                        withContext(Dispatchers.IO) { model.engine.insure(archive.chatId) }
                        model.engine.options.update { it.copy(noInsurance = false) }
                    }
                }
            } else TextAction("Отключить", enabled = !doing.busy) {
                model.ask(Dialog.Question("Отключить страховку «${archive.title}»?", "Новые файлы больше не будут копироваться, а удалённое в самом Telegram не вернётся. Запасная группа останется, удалить её можно в Telegram.", "Отключить") {
                    withContext(Dispatchers.IO) { model.engine.uninsure(archive.chatId) }
                })
            }
        }
        Progress(doing)
    }
}

fun insuranceState(insured: Boolean, view: ReserveView): String {
    val trouble = view.trouble
    return when {
        !insured -> "Не застрахована"
        view.isLost -> "Запасной группы больше нет"
        trouble?.reason == Refusal.Reason.BUSY -> "Telegram просит подождать, осталось скопировать ${Words.files(view.left)}"
        trouble != null -> "Копирование стоит. ${Messages.of(trouble)}"
        view.left > 0 -> "Копирую, осталось ${Words.files(view.left)}"
        else -> "Застрахована, запасная копия есть у всего"
    }
}

/** Выбор категории, а если групп несколько, то и группы. */
@Composable
fun ShelfChoice(archives: List<Archive>, chatId: Long, category: String, onChange: (Long, String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val archive = archives.firstOrNull { it.chatId == chatId } ?: return
    fun name(place: Archive, id: String) = (if (archives.size > 1) "${place.title}: " else "") + (place.categories[id]?.card?.name ?: "без категории").let { if (archives.size > 1) it else it.replaceFirstChar(Char::uppercase) }
    Box {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(skin.over).clickable(role = Role.DropdownList) { open = true }.heightIn(min = 54.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_folder), null, Modifier.size(22.dp), skin.sub)
            Text(name(archive, archive.categoryOf(category)), Modifier.weight(1f).padding(horizontal = 14.dp), color = skin.ink, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(painterResource(R.drawable.ic_down), null, Modifier.size(22.dp), skin.sub)
        }
        DropdownMenu(open, { open = false }) {
            for (place in archives) for (id in listOf("") + place.liveCategories.map(CategoryCard::id)) DropdownMenuItem({ Text(name(place, id)) }, {
                open = false
                onChange(place.chatId, id)
            })
        }
    }
}

private fun Archive.categoryOf(id: String) = if (categories[id]?.card?.gone == false) id else ""

@Composable
private fun EditBox(model: AppModel, tile: Tile, close: () -> Unit) {
    val archive = model.engine.catalog.find(tile.chatId) ?: return
    // Пока окошко открывали, материал могли исправить на другом устройстве.
    val held = archive.items[tile.item.id] ?: return
    val item = held.card
    val fresh = tile.copy(held = held)
    val doing = remember { Doing() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var name by remember { mutableStateOf(item.name) }
    var comment by remember { mutableStateOf(item.comment) }
    var category by remember { mutableStateOf(archive.categoryOf(item)) }
    var date by remember { mutableStateOf(Words.typed(item.created)) }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(item.mime)) { uri -> uri?.let { SavePlace(context).file(model, item, tile.chatId, it) } }
    // У сообщения есть только текст и категория: показывается то, что в комментарии.
    if (item.isNote) return DialogBox("Сообщение", { if (!doing.busy) close() }, {
        TextAction("Отмена", enabled = !doing.busy, onClick = close)
        TextAction("Сохранить", enabled = !doing.busy) {
            if (comment.isBlank()) doing.error = "Напишите что-нибудь."
            else scope.launch { if (doing.run { model.edit(fresh, item.name, category, comment.trim(), item.created) }) close() }
        }
    }) {
        Field(comment, "Текст", lines = 12) { comment = it.take(ItemCard.LONGEST_NOTE) }
        ShelfChoice(listOf(archive), archive.chatId, category) { _, id -> category = id }
        Progress(doing)
    }
    DialogBox("Сведения", { if (!doing.busy) close() }, {
        TextAction("Отмена", enabled = !doing.busy, onClick = close)
        TextAction("Сохранить", enabled = !doing.busy) {
            // Поле показывает минуты, а в карточке есть и секунды: пока дату не трогали, она остаётся прежней.
            val created = if (date.trim() == Words.typed(item.created)) item.created else Words.parseDate(date)
            when {
                name.isBlank() -> doing.error = "Напишите название."
                created == null -> doing.error = "Дату пишите так: 26.12.2026 или 26.12.2026 15:30."
                else -> scope.launch { if (doing.run { model.edit(fresh, name.trim(), category, comment.trim(), created) }) close() }
            }
        }
    }) {
        Note(
            listOf(
                item.kind.lowercase(), Words.size(item.size), if (item.width > 0) "${item.width} на ${item.height}" else "", if (item.seconds > 0) "длится ${Words.length(item.seconds)}" else "",
            ).filter { it.isNotEmpty() }.joinToString(),
        )
        Field(name, "Название", lines = 3) { name = it.take(250) }
        ShelfChoice(listOf(archive), archive.chatId, category) { _, id -> category = id }
        Field(comment, "Комментарий", lines = 5) { comment = it.take(4000) }
        Field(date, "Дата съёмки") { date = it.take(20) }
        TextAction("Сохранить обычную копию") {
            model.app.goingAway()
            saver.launch(item.name)
        }
        Progress(doing)
    }
}

@Composable
private fun MoveBox(model: AppModel, tiles: List<Tile>, close: () -> Unit) {
    val doing = remember { Doing() }
    val scope = rememberCoroutineScope()
    val archive = model.engine.catalog.find(tiles.first().chatId) ?: return
    if (tiles.any { it.chatId != archive.chatId }) return DialogBox("Материалы из разных групп", close) { Note("Перемещать можно только материалы одной группы: у каждой свои категории.", color = skin.ink) }
    DialogBox(if (tiles.size == 1) (if (tiles[0].item.isNote) "Переместить сообщение" else "Переместить «${tiles[0].item.name}»") else "Переместить ${Words.items(tiles.size)}", { if (!doing.busy) close() }, { TextAction("Отмена", enabled = !doing.busy, onClick = close) }) {
        for ((id, name) in listOf("" to "Без категории") + archive.liveCategories.map { it.id to it.name }) {
            Row(Modifier.fillMaxWidth().clickable(!doing.busy, role = Role.Button) {
                scope.launch {
                    if (doing.run { model.move(tiles, id) }) {
                        model.picked.clear()
                        close()
                    }
                }
            }.heightIn(min = 46.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_folder), null, Modifier.size(22.dp), skin.sub)
                Text(name, Modifier.padding(start = 18.dp), color = skin.ink, fontSize = 16.sp)
            }
        }
        Progress(doing)
    }
}

@Composable
private fun ImportBox(model: AppModel, dialog: Dialog.Import, close: () -> Unit) {
    val files = dialog.files
    val archives = model.engine.catalog.all
    var place by remember { mutableStateOf(dialog.chatId to dialog.category) }
    var name by remember { mutableStateOf(files[0].name) }
    var comment by remember { mutableStateOf("") }
    var date by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    DialogBox(if (files.size == 1) "Добавить файл" else "Добавить ${Words.files(files.size)}", close, {
        TextAction("Отмена", onClick = close)
        TextAction("Зашифровать и отправить") {
            val created = if (date.isBlank()) null else Words.parseDate(date)
            when {
                date.isNotBlank() && created == null -> error = "Дату пишите так: 26.12.2026 или 26.12.2026 15:30."
                files.size == 1 && name.isBlank() -> error = "Напишите название."
                else -> {
                    model.import(files, if (files.size == 1) listOf(name.trim()) else files.map { it.name }, place.first, place.second, comment.trim(), created)
                    close()
                }
            }
        }
    }) {
        for (file in files.take(4)) Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).background(skin.accent, CircleShape), Alignment.Center) { Icon(painterResource(Kinds.typeOf(Kinds.mimeOf(file.name)).icon), null, Modifier.size(20.dp), Color.White) }
            Column(Modifier.padding(start = 12.dp)) {
                Text(file.name, color = skin.ink, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (file.size >= 0) Note(Words.size(file.size))
            }
        }
        if (files.size > 4) Note("и ещё ${Words.files(files.size - 4)}")
        if (files.size == 1) Field(name, "Название", lines = 3) { name = it.take(250) }
        ShelfChoice(archives, place.first, place.second) { chat, category -> place = chat to category }
        Field(comment, "Комментарий", hint = "Необязательно", lines = 5) { comment = it.take(4000) }
        Field(date, "Дата съёмки", hint = "Возьму из самого файла") { date = it.take(20) }
        Note("Исходные файлы останутся на своих местах, обычными. Если они больше не нужны, удалите их сами, когда увидите, что всё отправлено.")
        ErrorText(error)
    }
}

@Composable
private fun Privacy() {
    @Composable
    fun part(title: String, color: Color, text: String) = Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, color = color, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Note(text, color = skin.ink)
    }
    part("Не видит", skin.green, "Сами фото, видео, звук и файлы. Миниатюры, названия, комментарии, категории и даты съёмки. Пароль и ключ архива. Всё это шифруется на телефоне, а в Telegram уходит набор случайных на вид байтов со случайным именем.")
    part("Видит", skin.warnText, "Что у вас есть эта группа, как она называется и кто в ней состоит. Когда и сколько файлов вы отправили, скачали и удалили. Размер каждого зашифрованного файла, а он почти равен размеру исходного. С какого адреса в интернете и с какого устройства вы вошли.")
    part("От чего приложение не защитит", skin.ink, "От вируса на самом телефоне, от того, кто узнал пароль и получил ключ, и от того, кто смотрит вам через плечо. Удалённое из группы вернуть нельзя, даже с ключом. Поэтому самое важное храните ещё где-нибудь.")
    part("С кем ещё связывается приложение", skin.ink, "Только с GitHub: там оно узнаёт, не вышла ли новая версия. О вас и об архиве при этом ничего не передаётся. Выключить это можно в настройках, на странице «Обновления».")
    Note("Шифрование: AES-256-GCM, ключ из пароля получается через Argon2id. Это общепринятые способы, своих мы не придумывали.")
}

/** Ключ восстановления: файл, который открывает архив на новом телефоне или компьютере. */
@Composable
private fun RecoveryBox(model: AppModel, close: () -> Unit) {
    val doing = remember { Doing() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var password by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf(false) }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) if (saveRecovery(context, uri, text)) {
            saved = true
            model.engine.options.update { it.copy(keySaved = true) }
        } else {
            doing.error = "Файл не записался. Попробуйте другое место."
        }
    }
    HideFromScreenshots(!com.mediasafe.app.BuildConfig.DEBUG)
    if (saved) return DialogBox("Ключ сохранён", close, { TextAction("Понятно", onClick = close) }) {
        Note("Держите файл в надёжном месте, отдельно от телефона и от записанного пароля.", color = skin.ink)
    }
    // Пароль проверяется, чтобы ключ не достался тому, кому вы на минуту дали телефон.
    val save = {
        scope.launch {
            doing.run {
                text = withContext(Dispatchers.Default) { if (model.engine.lock.isRight(password)) model.engine.lock.export(password) else "" }
                if (text.isEmpty()) doing.error = "Пароль не подошёл." else {
                    model.app.goingAway()
                    saver.launch(KEY_FILE)
                }
            }
        }
        Unit
    }
    DialogBox("Ключ восстановления", close, {
        TextAction("Отмена", onClick = close)
        TextAction("Сохранить файл", enabled = !doing.busy, onClick = save)
    }) {
        Note("Это файл. Он открывает архив на компьютере или новом телефоне, если с этим что-то случится. Файл зашифрован паролем архива, и без пароля он бесполезен.", color = skin.ink)
        SecretField(password, "Пароль архива", onDone = save) { password = it }
        Progress(doing)
    }
}

/** Код, по которому подключится другой телефон: в нём зашифровано всё, что иначе пришлось бы набирать. */
@Composable
private fun LinkBox(model: AppModel, close: () -> Unit) {
    val doing = remember { Doing() }
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    HideFromScreenshots(!com.mediasafe.app.BuildConfig.DEBUG)
    val show = {
        scope.launch {
            doing.run {
                val text = withContext(Dispatchers.Default) { model.engine.link(password) }
                if (text == null) doing.error = "Пароль не подошёл." else code = text
            }
        }
        Unit
    }
    if (code.isEmpty()) return DialogBox("Подключить другой телефон", close, {
        TextAction("Отмена", onClick = close)
        TextAction("Показать код", enabled = !doing.busy, onClick = show)
    }) {
        Note("Здесь появится код. Другой телефон прочитает его камерой и сам узнает всё, что нужно: api_id и api_hash, ваш номер, ключ архива и группу.", color = skin.ink)
        SecretField(password, "Пароль архива", onDone = show) { password = it }
        Note("Код зашифрован этим паролем и через интернет не идёт. Но показывать его посторонним всё равно не стоит.")
        Progress(doing)
    }
    DialogBox("Подключить другой телефон", close, {
        TextAction("Готово") {
            // Ключ теперь есть на двух устройствах, и напоминать о нём незачем.
            model.engine.options.update { it.copy(keySaved = true) }
            close()
        }
    }) {
        val picture = remember(code) { qr(code) }
        Image(picture.asImageBitmap(), "Код для другого телефона", Modifier.align(Alignment.CenterHorizontally).size(272.dp).background(Color.White, RoundedCornerShape(10.dp)).padding(6.dp), filterQuality = FilterQuality.None)
        Note("1. На другом телефоне откройте МедиаСейф и нажмите «Подключить к компьютеру».", color = skin.ink)
        Note("2. Наведите камеру на этот код и введите пароль архива.", color = skin.ink)
        Note("3. Введите короткий код, который пришлёт Telegram.", color = skin.ink)
    }
}

private fun qr(text: String): Bitmap {
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2))
    val pixels = IntArray(matrix.width * matrix.height) { if (matrix[it % matrix.width, it / matrix.width]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
    return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
}

@Composable
private fun PasswordBox(model: AppModel, close: () -> Unit) {
    val doing = remember { Doing() }
    val scope = rememberCoroutineScope()
    var old by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var done by remember { mutableStateOf(false) }
    if (done) return DialogBox("Пароль сменён", close, { TextAction("Понятно", onClick = close) }) {
        Note("Файл с ключом восстановления, который вы сохранили раньше, открывается прежним паролем. Сохраните новый, чтобы не путаться.", color = skin.ink)
    }
    DialogBox("Сменить пароль архива", { if (!doing.busy) close() }, {
        TextAction("Отмена", enabled = !doing.busy, onClick = close)
        TextAction("Сменить", enabled = !doing.busy) {
            when {
                next.length < ArchiveLock.SHORTEST_PASSWORD -> doing.error = "Нужно не меньше ${ArchiveLock.SHORTEST_PASSWORD} знаков. Лучше всего фраза из нескольких слов."
                next != again -> doing.error = "Новые пароли не совпадают."
                else -> scope.launch {
                    doing.run {
                        if (withContext(Dispatchers.Default) { model.engine.lock.changePassword(old, next) }) {
                            model.engine.options.update { it.copy(keySaved = false) }
                            done = true
                        } else {
                            doing.error = "Прежний пароль не подошёл."
                        }
                    }
                }
            }
        }
    }) {
        SecretField(old, "Прежний пароль") { old = it }
        SecretField(next, "Новый пароль") { next = it }
        SecretField(again, "Новый ещё раз", onDone = {}) { again = it }
        Note("Пароль сменится на этом телефоне. На других устройствах останется прежний, пока вы не смените его и там.")
        Progress(doing)
    }
}

/** Почему не вышло обновиться, словами. */
fun explainUpdate(error: IOException) = when (error) {
    is UpdateBrokenException -> "Скачалось не то, что подписано, и приложение это не поставило. Попробуйте позже."
    is PageClosedException -> "Страница программы на GitHub пока закрыта, поэтому узнать о новой версии нельзя."
    is NotInstalledException -> "Android не принял обновление. Попробуйте ещё раз."
    else -> if ("ENOSPC" in error.message.orEmpty() || "No space" in error.message.orEmpty()) "В телефоне закончилась память." else "Нет связи с GitHub. Проверьте интернет и попробуйте ещё раз."
}

/** Новая версия: что в ней нового, скачивание и установка. Ставит её Android и сам спрашивает согласие. */
@Composable
private fun UpdateBox(model: AppModel, release: Release, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val answer by model.app.installing.collectAsStateWithLifecycle()
    var share by remember { mutableStateOf<Float?>(null) }
    var trouble by remember { mutableStateOf("") }
    // Android ставит приложения только от того, кому это разрешили, и разрешение даётся на отдельной странице.
    var needsLeave by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { model.app.installing.value = "" }
    fun start() {
        needsLeave = false
        trouble = ""
        model.app.installing.value = ""
        share = 0f
        scope.launch {
            try {
                val file = model.app.updates.download(release) { share = it }
                withContext(Dispatchers.IO) { Installing.start(model.app, file) }
            } catch (e: IOException) {
                trouble = explainUpdate(e)
            } finally {
                share = null
            }
        }
    }
    val leave = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { if (Installing.isAllowed(model.app)) start() }
    DialogBox(if (needsLeave) "Разрешите обновления" else "Вышла версия ${release.number}", close, {
        TextAction(if (share == null) "Позже" else "Отмена", onClick = close)
        if (needsLeave) TextAction("Открыть настройку") {
            model.app.goingAway()
            try {
                leave.launch(Installing.leavePage(model.app))
            } catch (_: ActivityNotFoundException) {
                // Такой страницы в телефоне нет. Тогда о разрешении спросит сам установщик.
                start()
            }
        } else TextAction("Обновить", enabled = share == null) { if (Installing.isAllowed(model.app)) start() else needsLeave = true }
    }) {
        if (needsLeave) {
            Text("Android ставит новые версии, только если вы разрешили это приложению. Сейчас откроется его настройка: включите там переключатель и вернитесь назад. Это нужно один раз.", color = skin.ink, fontSize = 15.sp, lineHeight = 21.sp)
            return@DialogBox
        }
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            for (note in release.notes) Row {
                Box(Modifier.padding(top = 8.dp, end = 11.dp).size(5.dp).background(skin.accent, CircleShape))
                Text(note, color = skin.ink, fontSize = 15.sp, lineHeight = 21.sp)
            }
        }
        val mobile = remember { model.app.getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered }
        Note("Скачается ${Words.size(release.android?.size ?: 0)}${if (mobile) " через мобильный интернет" else ""}. Потом Android спросит согласие и закроет приложение на несколько секунд. Архив и вход останутся как есть.")
        Note("Если Google Play Защита предложит проверить приложение, соглашайтесь: ваших данных в нём нет.")
        share?.let { LinearProgressIndicator({ it }, Modifier.fillMaxWidth(), color = skin.accent, trackColor = skin.line) }
        ErrorText(trouble.ifEmpty { answer })
    }
}
