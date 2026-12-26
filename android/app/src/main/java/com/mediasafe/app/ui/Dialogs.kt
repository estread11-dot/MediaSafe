package com.mediasafe.app.ui

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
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
import androidx.compose.ui.window.DialogProperties
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.mediasafe.app.R
import com.mediasafe.app.media.Kinds
import com.mediasafe.app.storage.ArchiveLock
import com.mediasafe.app.telegram.TdError
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.CategoryCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import androidx.compose.ui.window.Dialog as Window

@Composable
fun Dialogs(model: AppModel) {
    for (dialog in model.dialogs.toList()) {
        val close = { model.close(dialog) }
        when (dialog) {
            is Dialog.Question -> Ask(dialog, close)
            is Dialog.Info -> Box(dialog.title, close, { TextAction("Понятно", onClick = close) }) { Note(dialog.text, color = skin.ink) }
            is Dialog.CategoryName -> NameBox(dialog, close)
            is Dialog.Edit -> EditBox(model, dialog.tile, close)
            is Dialog.Move -> MoveBox(model, dialog.tiles, close)
            is Dialog.Import -> ImportBox(model, dialog, close)
            Dialog.Picker -> Box("Добавить группу или канал", close) {
                Picker {
                    model.connect(it)
                    close()
                }
            }
            Dialog.Privacy -> Box("Что видит Telegram", close, { TextAction("Понятно", onClick = close) }) { Privacy() }
            Dialog.Recovery -> RecoveryBox(model, close)
            Dialog.Password -> PasswordBox(model, close)
            is Dialog.Saving -> Box("Сохраняю обычную копию", close, { TextAction("Отмена", onClick = close) }) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        }
    }
}

/** Окошко поверх экрана. Длинное прокручивается, а кнопки внизу остаются на виду. */
@Composable
private fun Box(title: String, close: () -> Unit, buttons: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) = Window(close, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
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
    Box(question.title, { if (!doing.busy) close() }, {
        TextAction("Отмена", enabled = !doing.busy, onClick = close)
        TextAction(question.accept, color = if (question.danger) skin.red else skin.link, enabled = !doing.busy) { scope.launch { if (doing.run(question.work)) close() } }
    }) {
        Note(question.text, color = skin.ink)
        Progress(doing)
    }
}

@Composable
private fun NameBox(dialog: Dialog.CategoryName, close: () -> Unit) {
    var name by remember { mutableStateOf(dialog.before) }
    var error by remember { mutableStateOf("") }
    val save = {
        val wanted = name.trim()
        when {
            wanted.isEmpty() -> error = "Напишите название."
            wanted != dialog.before && dialog.taken.any { it.equals(wanted, ignoreCase = true) } -> error = "Категория «$wanted» уже есть."
            else -> {
                if (wanted != dialog.before) dialog.save(wanted)
                close()
            }
        }
    }
    Box(dialog.title, close, {
        TextAction("Отмена", onClick = close)
        TextAction(dialog.accept, onClick = save)
    }) {
        Field(name, "Название", hint = "Например, Лисы", onDone = save) { name = it.take(100) }
        Note("Название тоже шифруется, Telegram его не увидит.")
        ErrorText(error)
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
    Box("Сведения", { if (!doing.busy) close() }, {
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
                item.type.title.lowercase(), Words.size(item.size), if (item.width > 0) "${item.width} на ${item.height}" else "", if (item.seconds > 0) "длится ${Words.length(item.seconds)}" else "",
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
    if (tiles.any { it.chatId != archive.chatId }) return Box("Материалы из разных групп", close) { Note("Перемещать можно только материалы одной группы: у каждой свои категории.", color = skin.ink) }
    Box(if (tiles.size == 1) "Переместить «${tiles[0].item.name}»" else "Переместить ${Words.items(tiles.size)}", { if (!doing.busy) close() }, { TextAction("Отмена", enabled = !doing.busy, onClick = close) }) {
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
    Box(if (files.size == 1) "Добавить файл" else "Добавить ${Words.files(files.size)}", close, {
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
    Note("Шифрование: AES-256-GCM, ключ из пароля получается через Argon2id. Это общепринятые способы, своих мы не придумывали.")
}

@Composable
private fun RecoveryBox(model: AppModel, close: () -> Unit) {
    val doing = remember { Doing() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var password by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf(false) }
    val remembered = { model.engine.options.update { it.copy(keySaved = true) } }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) if (saveRecovery(context, uri, text)) {
            saved = true
            remembered()
        } else {
            doing.error = "Файл не записался. Попробуйте другое место."
        }
    }
    HideFromScreenshots(!com.mediasafe.app.BuildConfig.DEBUG)
    // Пароль проверяется, чтобы ключ не достался тому, кому вы на минуту дали телефон.
    val show = {
        scope.launch {
            doing.run {
                val fits = withContext(Dispatchers.Default) { model.engine.lock.isRight(password).also { if (it) text = model.engine.lock.export(password) } }
                if (!fits) doing.error = "Пароль не подошёл."
            }
        }
        Unit
    }
    if (text.isEmpty()) return Box("Ключ восстановления", close, {
        TextAction("Отмена", onClick = close)
        TextAction("Показать", enabled = !doing.busy, onClick = show)
    }) {
        Note("Он открывает архив на другом устройстве: на компьютере или на новом телефоне. Ключ зашифрован паролем архива, и без пароля он бесполезен.", color = skin.ink)
        SecretField(password, "Пароль архива", onDone = show) { password = it }
        Progress(doing)
    }
    Box("Ключ восстановления", close, {
        TextAction("Код прочитан") {
            remembered()
            close()
        }
        TextAction("Сохранить файл") {
            model.app.goingAway()
            saver.launch(KEY_FILE)
        }
    }) {
        val code = remember(text) { qr(text) }
        Image(code.asImageBitmap(), "Код для другого телефона", Modifier.align(Alignment.CenterHorizontally).size(240.dp).background(Color.White, RoundedCornerShape(10.dp)).padding(8.dp), filterQuality = FilterQuality.None)
        Note("Другой телефон прочитает этот код камерой: на вопрос об архиве ответьте на нём «Да, на компьютере или другом телефоне». Понадобится пароль архива.", color = skin.ink)
        Note("Для компьютера и на случай поломки сохраните файл и держите его в надёжном месте, отдельно от записанного пароля.", color = skin.ink)
        if (saved) Note("Ключ сохранён.", color = skin.green)
        ErrorText(doing.error)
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
    if (done) return Box("Пароль сменён", close, { TextAction("Понятно", onClick = close) }) {
        Note("Файл с ключом восстановления, который вы сохранили раньше, открывается прежним паролем. Сохраните новый, чтобы не путаться.", color = skin.ink)
    }
    Box("Сменить пароль архива", { if (!doing.busy) close() }, {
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

