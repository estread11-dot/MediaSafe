package com.mediasafe.app.ui

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.R
import com.mediasafe.app.storage.Section
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.ItemCard
import com.mediasafe.app.vault.ItemType
import java.io.FileNotFoundException
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Чат группы или категории: лента на обоях, а сверху и снизу плавающие плашки, как в новом Telegram. */
@Composable
fun ShelfScreen(model: AppModel, archives: List<Archive>, place: Screen.Shelf) {
    val archive = archives.firstOrNull { it.chatId == place.chatId } ?: return LaunchedEffect(Unit) { model.back() }.let { }
    val live = archive.liveCategories
    val category = place.category?.takeIf { id -> id.isEmpty() || live.any { it.id == id } }
    val totals by produceState(emptyMap<Section, Int>(), archive, category) { value = withContext(Dispatchers.Default) { Places.totals(listOf(archive), category = category) } }
    val density = LocalDensity.current
    var top by remember { mutableStateOf(112.dp) }
    var bottom by remember { mutableStateOf(66.dp) }

    StatusIcons(!skin.dark, !skin.dark)
    Box(Modifier.fillMaxSize().background(skin.back)) {
        FeedList(model, archives, archive.chatId, category, place.section, PaddingValues(top = top, bottom = if (model.search == null) bottom else lowEdge()), Modifier.fillMaxSize())
        Column(
            Modifier.align(Alignment.TopCenter).onSizeChanged { top = with(density) { it.height.toDp() } }.windowInsetsPadding(WindowInsets.statusBars).padding(8.dp, 4.dp),
            Arrangement.spacedBy(7.dp),
        ) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), Arrangement.spacedBy(7.dp), Alignment.CenterVertically) {
                when {
                    model.picked.isNotEmpty() -> PickedActions(model)
                    model.search != null -> SearchPill(model, Modifier.floating())
                    else -> {
                        RoundAction(R.drawable.ic_back, "Назад") { model.back() }
                        Row(
                            Modifier.weight(1f).heightIn(min = 48.dp).floating().clickable(onClickLabel = "Сведения", role = Role.Button) { model.open(Screen.Info(archive.chatId, category)) }.padding(start = 5.dp, end = 14.dp),
                            Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
                        ) {
                            if (category == null) GroupFace(model, archive, 38.dp) else CategoryFace(model, archive.chatId, archive.categories[category], 38.dp)
                            Column {
                                val title = if (category == null) archive.title else archive.categories[category]?.card?.name ?: "Без категории"
                                Text(title, Modifier.semantics { heading() }, color = skin.ink, fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val count = totals[place.section] ?: 0
                                Text(if (count > 0) place.section.count(count) else if (archive.isComplete) "пусто" else "читаю каталог…", color = skin.sub, fontSize = 13.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        RoundAction(R.drawable.ic_search, "Поиск") { model.search = "" }
                        ShelfMenu(model, archives, archive.chatId, category, place.section)
                    }
                }
            }
            val loose = remember(archive) { live.isNotEmpty() && archive.items.values.any { archive.categoryOf(it.card).isEmpty() } }
            if (model.search == null && (live.isNotEmpty() || place.section != Section.ALL)) Row(Modifier.floating().horizontalScroll(rememberScrollState()).padding(4.dp)) {
                // Пришли с вкладки «Фото»: видны одни фотографии. Нажатие возвращает всё.
                if (place.section != Section.ALL) PillTab(place.section.title, true, label = "Показать всё, а не только «${place.section.title}»", face = { Icon(painterResource(R.drawable.ic_close), null, Modifier.size(16.dp), skin.link) }) { model.turnTo(Section.ALL) }
                if (live.isNotEmpty()) PillTab("Все", category == null) { model.turnTo(null) }
                for (known in live) PillTab(known.name, category == known.id, face = { CategoryFace(model, archive.chatId, archive.categories[known.id], 21.dp) }) { model.turnTo(known.id) }
                if (loose) PillTab("Без категории", category == "") { model.turnTo("") }
            }
            StatusStrip(model)
            MusicStrip(model)
        }
        if (model.search == null) Composer(model, archive.chatId, category, Modifier.align(Alignment.BottomCenter).onSizeChanged { bottom = with(density) { it.height.toDp() } })
    }
}

/** Сколько места снизу занимают клавиатура или кнопки телефона: найденное не должно прятаться за ними. */
@Composable
fun lowEdge(): Dp = WindowInsets.navigationBars.union(WindowInsets.ime).asPaddingValues().calculateBottomPadding()

/** Строка для сообщения, как в чате: скрепка добавляет файлы, а справа камера или, когда есть что отправить, стрелка. */
@Composable
private fun Composer(model: AppModel, chatId: Long, category: String?, modifier: Modifier) {
    val place = category.orEmpty()
    val key = model.draftKey(chatId, place)
    val text = model.drafts[key].orEmpty()
    val attach = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { model.chosen(it, chatId, place) }
    Row(modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)).padding(8.dp, 6.dp), Arrangement.spacedBy(7.dp), Alignment.Bottom) {
        Row(Modifier.weight(1f).heightIn(min = 48.dp).floating(RoundedCornerShape(24.dp)), verticalAlignment = Alignment.Bottom) {
            Box(Modifier.weight(1f).heightIn(min = 48.dp).padding(start = 18.dp, top = 12.dp, bottom = 12.dp), Alignment.CenterStart) {
                if (text.isEmpty()) Text("Сообщение", color = skin.sub, fontSize = 16.5.sp, lineHeight = 21.sp)
                BasicTextField(
                    text, { if (it.isEmpty()) model.drafts.remove(key) else model.drafts[key] = it }, Modifier.fillMaxWidth().semantics { contentDescription = "Сообщение" },
                    textStyle = TextStyle(color = skin.ink, fontSize = 16.5.sp, lineHeight = 21.sp), maxLines = 7, cursorBrush = SolidColor(skin.accent),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                )
            }
            IconAction(R.drawable.ic_attach, "Добавить файлы", skin.sub) {
                model.app.goingAway()
                attach.launch(arrayOf("*/*"))
            }
        }
        if (text.isBlank()) RoundAction(R.drawable.ic_camera, "Камера", side = 48.dp, tint = Color.White, fill = skin.accent) {
            model.aim(chatId, category)
            model.open(Screen.Camera)
        } else RoundAction(R.drawable.ic_send, "Отправить", side = 48.dp, tint = Color.White, fill = skin.accent) { model.send(chatId, place) }
    }
}

@Composable
private fun ShelfMenu(model: AppModel, archives: List<Archive>, chatId: Long, category: String?, section: Section) {
    val options by model.engine.options.state.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }

    @Composable
    fun line(icon: Int, text: String, work: () -> Unit) = DropdownMenuItem({ Text(text) }, { open = false; work() }, leadingIcon = { Icon(painterResource(icon), null, Modifier.size(22.dp), skin.sub) })
    Box {
        RoundAction(R.drawable.ic_more, "Меню") { open = true }
        DropdownMenu(open, { open = false }) {
            line(R.drawable.ic_calendar, "Календарь") { model.ask(Dialog.Calendar(Shelves.find(archives, chatId, category, "", section), LocalDate.now())) }
            DropdownMenuItem(
                { Text("Группировать картинки\nи видео") }, { open = false; model.engine.options.update { it.copy(groupPictures = !it.groupPictures) } },
                leadingIcon = { Icon(painterResource(R.drawable.ic_album), null, Modifier.size(22.dp), skin.sub) },
                trailingIcon = { if (options.groupPictures) Icon(painterResource(R.drawable.ic_check), "Включено", Modifier.size(20.dp), skin.link) },
            )
            archives.firstOrNull { it.chatId == chatId }?.let { archive ->
                val opened by model.engine.trusted.state.collectAsStateWithLifecycle()
                val trust = remember(archive, category, opened) { TrustCount.of(archive, category, opened) }
                if (trust.fresh > 0) line(R.drawable.ic_lock_open, "Доверять всем видео") { model.trustAll(archive.chatId, category) }
                if (trust.opened > 0) line(R.drawable.ic_lock, "Удалить открытые видео (${trust.opened})") { model.eraseOpened(archive.chatId, category) }
            }
            line(R.drawable.ic_palette, "Обои") { model.open(Screen.Papers) }
            line(R.drawable.ic_add, "Новая категория") { model.askForCategory(chatId) { model.turnTo(it) } }
        }
    }
}

/** Что можно сделать с выбранным: стоит на месте шапки. */
@Composable
fun RowScope.PickedActions(model: AppModel) {
    val context = LocalContext.current
    val tiles = model.picked.values.toList()
    val chatId = tiles.firstOrNull()?.chatId ?: 0
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) SavePlace(context).folder(model, tiles.map { it.item }, chatId, tree)
    }
    RoundAction(R.drawable.ic_close, "Снять выбор") { model.picked.clear() }
    Row(Modifier.weight(1f).height(48.dp).floating().padding(start = 18.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("${tiles.size}", Modifier.weight(1f).semantics { contentDescription = "Выбрано: ${tiles.size}" }, color = skin.ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        if (tiles.size == 1) IconAction(R.drawable.ic_edit, "Сведения и правка") { model.ask(Dialog.Edit(tiles[0])) }
        IconAction(R.drawable.ic_folder, "Переместить в категорию") { model.ask(Dialog.Move(tiles)) }
        val trusted by model.engine.trusted.state.collectAsStateWithLifecycle()
        if (tiles.isNotEmpty() && tiles.all { it.item.type == ItemType.VIDEO && it.chatId == chatId }) {
            if (tiles.all { it.item.id in trusted }) IconAction(R.drawable.ic_lock, "Больше не доверять") { model.distrust(tiles) }
            else IconAction(R.drawable.ic_lock_open, if (tiles.size == 1) "Доверять этому видео" else "Доверять этим видео") { model.trust(tiles) }
        }
        if (tiles.all { it.item.isNote }) IconAction(R.drawable.ic_copy, "Скопировать текст") { model.copyText(tiles) } else IconAction(R.drawable.ic_save, "Сохранить обычные копии") {
            model.app.goingAway()
            folder.launch(null)
        }
        IconAction(R.drawable.ic_delete, "Удалить из Telegram") { model.askToDelete(tiles) }
    }
}

/** Куда пользователь попросил положить обычные копии. */
class SavePlace(private val context: Context) {
    private val made = mutableListOf<Uri>()

    fun file(model: AppModel, item: ItemCard, chatId: Long, uri: Uri) {
        made += uri
        model.saveCopies(listOf(item to { context.contentResolver.openOutputStream(uri, "w") }), chatId, ::undo)
    }

    fun folder(model: AppModel, items: List<ItemCard>, chatId: Long, tree: Uri) {
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        model.saveCopies(
            items.map { item ->
                item to {
                    // Если такое имя уже есть, система сама добавит к нему номер.
                    val uri = DocumentsContract.createDocument(context.contentResolver, parent, item.mime, item.name) ?: throw FileNotFoundException()
                    made += uri
                    context.contentResolver.openOutputStream(uri, "w")
                }
            },
            chatId, ::undo,
        )
    }

    /** Стирает недописанное. Готовые копии остаются. */
    private fun undo(done: Int) {
        for (uri in made.drop(done)) try {
            DocumentsContract.deleteDocument(context.contentResolver, uri)
        } catch (_: Exception) {
            // Хранилище не умеет удалять или файла уже нет.
        }
    }
}

/** Кружок поверх миниатюры, пока материал не лежит в Telegram. */
@Composable
fun Mark(fate: Fate, side: Int = 42) {
    val (icon, label) = when (fate) {
        Fate.Stored -> return
        Fate.Waiting -> R.drawable.ic_clock to "Ждёт отправки"
        is Fate.Sending -> R.drawable.ic_cloud to "Отправляется"
        Fate.Refused -> R.drawable.ic_warning to "Telegram не принял"
        Fate.Missing -> R.drawable.ic_cloud to "Файла пока нет в Telegram"
    }
    Box(Modifier.size(side.dp).background(if (fate == Fate.Refused) skin.red else Color(0x99000000), CircleShape), Alignment.Center) {
        Icon(painterResource(icon), label, Modifier.size((side * 0.46f).dp), Color.White)
        if (fate is Fate.Sending) Ring(fate.fraction, (side - 6).dp)
    }
}
