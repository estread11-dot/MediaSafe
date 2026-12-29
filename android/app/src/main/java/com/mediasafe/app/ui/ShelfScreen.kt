package com.mediasafe.app.ui

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.R
import com.mediasafe.app.storage.Section
import com.mediasafe.app.storage.ShelfView
import com.mediasafe.app.storage.SortBy
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.ItemCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.time.LocalDate

/** Чат группы или категории: лента на обоях, а сверху и снизу плавающие плашки, как в новом Telegram. */
@Composable
fun ShelfScreen(model: AppModel, archives: List<Archive>, place: Screen.Shelf) {
    val archive = archives.firstOrNull { it.chatId == place.chatId } ?: return LaunchedEffect(Unit) { model.back() }.let { }
    val live = archive.liveCategories
    val category = place.category?.takeIf { id -> id.isEmpty() || live.any { it.id == id } }
    val options by model.engine.options.state.collectAsStateWithLifecycle()
    val totals by produceState(emptyMap<Section, Int>(), archive, category) { value = withContext(Dispatchers.Default) { Places.totals(listOf(archive), category = category) } }
    val density = LocalDensity.current
    var top by remember { mutableStateOf(112.dp) }
    var bottom by remember { mutableStateOf(66.dp) }

    StatusIcons(!skin.dark, !skin.dark)
    Box(Modifier.fillMaxSize().background(skin.back)) {
        ShelfItems(model, archives, archive.chatId, category, place.section, PaddingValues(top = top, bottom = if (model.search == null) bottom else lowEdge()), Modifier.fillMaxSize())
        // Плитки под часами телефона и под шапкой гаснут, иначе за ними ничего не разобрать.
        if (options.view != ShelfView.FEED) {
            Box(Modifier.fillMaxWidth().height(top).background(Brush.verticalGradient(listOf(skin.back, skin.back.copy(alpha = 0.7f), skin.back.copy(alpha = 0f)))))
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(bottom).background(Brush.verticalGradient(listOf(skin.back.copy(alpha = 0f), skin.back))))
        }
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

/** Лента, плитки или строки: что выбрано в меню. [insets] — сколько места сверху и снизу занимают плашки. */
@Composable
fun ShelfItems(model: AppModel, archives: List<Archive>, chatId: Long?, category: String?, section: Section, insets: PaddingValues, modifier: Modifier = Modifier) {
    val options by model.engine.options.state.collectAsStateWithLifecycle()
    if (options.view == ShelfView.FEED) FeedList(model, archives, chatId, category, section, insets, modifier) else ShelfGrid(model, archives, chatId, category, section, insets, modifier)
}

@Composable
private fun ShelfMenu(model: AppModel, archives: List<Archive>, chatId: Long, category: String?, section: Section) {
    val options by model.engine.options.state.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }

    @Composable
    fun line(icon: Int, text: String, chosen: Boolean = false, work: () -> Unit) = DropdownMenuItem(
        { Text(text, color = if (chosen) skin.link else skin.ink) }, { open = false; work() }, leadingIcon = { Icon(painterResource(icon), null, Modifier.size(22.dp), if (chosen) skin.link else skin.sub) },
    )
    Box {
        RoundAction(R.drawable.ic_more, "Меню") { open = true }
        DropdownMenu(open, { open = false }) {
            if (options.view == ShelfView.FEED) {
                line(R.drawable.ic_calendar, "Календарь") { model.ask(Dialog.Calendar(Shelves.find(archives, chatId, category, "", section), LocalDate.now())) }
                DropdownMenuItem(
                    { Text("Группировать картинки\nи видео") }, { open = false; model.engine.options.update { it.copy(groupPictures = !it.groupPictures) } },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_album), null, Modifier.size(22.dp), skin.sub) },
                    trailingIcon = { if (options.groupPictures) Icon(painterResource(R.drawable.ic_check), "Включено", Modifier.size(20.dp), skin.link) },
                )
                line(R.drawable.ic_palette, "Обои") { model.open(Screen.Papers) }
            }
            line(R.drawable.ic_add, "Новая категория") { model.askForCategory(chatId) { model.turnTo(it) } }
            HorizontalDivider(color = skin.line)
            for ((view, icon, title) in listOf(Triple(ShelfView.FEED, R.drawable.ic_feed, "Лентой"), Triple(ShelfView.TILES, R.drawable.ic_grid, "Плитками"), Triple(ShelfView.LIST, R.drawable.ic_list, "Списком")))
                line(icon, title, options.view == view) { model.engine.options.update { it.copy(view = view) } }
            // В ленте порядок всегда один: как добавляли.
            if (options.view != ShelfView.FEED) {
                HorizontalDivider(color = skin.line)
                for ((sort, title) in listOf(SortBy.DATE to "По дате", SortBy.NAME to "По названию", SortBy.TYPE to "По типу", SortBy.SIZE to "По размеру")) DropdownMenuItem(
                    { Text(title) },
                    {
                        open = false
                        // Повторный выбор того же порядка разворачивает его.
                        model.engine.options.update { it.copy(sort = sort, sortBackwards = it.sort == sort && !it.sortBackwards) }
                    },
                    leadingIcon = { if (options.sort == sort) Icon(painterResource(if (options.sortBackwards) R.drawable.ic_up else R.drawable.ic_down), "Выбрано", Modifier.size(22.dp), skin.link) else Box(Modifier.size(22.dp)) },
                )
            }
        }
    }
}

@Composable
private fun RowScope.PickedActions(model: AppModel) {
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

/** Плитки или строки. Скачиваются и расшифровываются только миниатюры того, что видно. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ShelfGrid(model: AppModel, archives: List<Archive>, chatId: Long?, category: String?, section: Section, insets: PaddingValues, modifier: Modifier = Modifier) {
    val engine = model.engine
    val options by engine.options.state.collectAsStateWithLifecycle()
    val asList = options.view == ShelfView.LIST
    val fates = rememberFates(model, archives)
    val search = model.search.orEmpty()
    val rows by produceState<List<ShelfRow>?>(null, archives, chatId, category, section, search, options) {
        value = withContext(Dispatchers.Default) { Shelves.lay(archives, chatId.takeIf { search.isBlank() }, category.takeIf { search.isBlank() }, search, options, if (search.isBlank()) section else Section.ALL) }
    }
    val shown = rows ?: return Box(modifier.fillMaxSize())
    val tiles = remember(shown) { shown.filterIsInstance<ShelfRow.Item>().map { it.tile } }
    if (tiles.isEmpty()) return Column(modifier.fillMaxSize().padding(40.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Logo(88.dp)
        val complete = chatId == null || archives.firstOrNull { it.chatId == chatId }?.isComplete != false
        Note(if (search.isNotBlank()) "Ничего не нашлось" else if (!complete) "Читаю каталог…" else "Здесь пока пусто.\nДобавьте файлы или снимите что-нибудь камерой.", Modifier.padding(top = 18.dp), align = TextAlign.Center)
    }
    val state = rememberLazyGridState()
    LaunchedEffect(category, section, search, options.sort, options.sortBackwards) { state.scrollToItem(0) }
    Box(modifier.fillMaxSize()) {
        LazyVerticalGrid(
            if (asList) GridCells.Fixed(1) else GridCells.Adaptive(112.dp), Modifier.fillMaxSize(), state, PaddingValues(top = insets.calculateTopPadding(), bottom = insets.calculateBottomPadding() + 12.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(if (asList) 0.dp else 2.dp),
        ) {
            items(
                shown,
                key = { row -> if (row is ShelfRow.Item) row.tile.key else "# ${(row as ShelfRow.Heading).text}" },
                span = { row -> GridItemSpan(if (row is ShelfRow.Item) 1 else maxLineSpan) },
                contentType = { row -> row is ShelfRow.Item },
            ) { row ->
                when (row) {
                    is ShelfRow.Heading -> Text(row.text, Modifier.padding(16.dp, 12.dp, 16.dp, 6.dp), color = skin.link, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    is ShelfRow.Item -> {
                        val tile = row.tile
                        val fate = fates.of(tile)
                        val chosen = model.picked.containsKey(tile.key)
                        val press = Modifier.combinedClickable(onLongClick = { model.toggle(tile) }) { model.press(tile, tiles) }
                        if (asList) ListRow(model, tile, fate, chosen, press) else TileBox(model, tile, fate, chosen, press)
                    }
                }
            }
        }
        Lift(state, insets, smooth = asList)
    }
}

@Composable
private fun TileBox(model: AppModel, tile: Tile, fate: Fate, chosen: Boolean, press: Modifier) = Box(
    Modifier.aspectRatio(1f).background(skin.tile).then(press).semantics { contentDescription = tile.item.name; selected = chosen },
    Alignment.Center,
) {
    val picture = rememberThumb(model, tile)
    if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    if (tile.item.thumb > 0 && isVeiled(model, tile)) Veil()
    if (tile.item.thumb == 0) Column(Modifier.padding(6.dp), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
        Box(Modifier.size(40.dp).background(skin.accent, CircleShape), Alignment.Center) { Icon(painterResource(tile.item.icon), null, Modifier.size(21.dp), Color.White) }
        Text(tile.caption, color = skin.ink, fontSize = 12.sp, lineHeight = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
    }
    if (tile.item.seconds > 0) Row(Modifier.align(Alignment.BottomEnd).padding(4.dp).background(Color(0x80000000), CircleShape).padding(6.dp, 1.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(Words.length(tile.item.seconds), color = Color.White, fontSize = 11.5.sp)
    }
    Mark(fate)
    if (chosen) Box(Modifier.fillMaxSize().background(Color(0x4040A7E3)).border(3.dp, skin.accent)) {
        Box(Modifier.align(Alignment.TopEnd).padding(6.dp).size(22.dp).background(skin.accent, CircleShape).border(1.5.dp, Color.White, CircleShape), Alignment.Center) { Icon(painterResource(R.drawable.ic_check), null, Modifier.size(14.dp), Color.White) }
    }
}

@Composable
private fun ListRow(model: AppModel, tile: Tile, fate: Fate, chosen: Boolean, press: Modifier) = Row(
    Modifier.fillMaxWidth().background(if (chosen) skin.over else Color.Transparent).then(press).heightIn(min = 68.dp).padding(14.dp, 6.dp).semantics { selected = chosen },
    Arrangement.spacedBy(14.dp),
    Alignment.CenterVertically,
) {
    Box(Modifier.size(54.dp).clip(RoundedCornerShape(8.dp)).background(skin.tile), Alignment.Center) {
        val picture = rememberThumb(model, tile)
        if (tile.item.thumb > 0 && isVeiled(model, tile)) Veil()
        if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) else if (tile.item.thumb == 0) Icon(painterResource(tile.item.icon), null, Modifier.size(24.dp), skin.accent)
        Mark(fate, 34)
        if (chosen) Box(Modifier.fillMaxSize().background(Color(0x9940A7E3)), Alignment.Center) { Icon(painterResource(R.drawable.ic_check), null, Modifier.size(24.dp), Color.White) }
    }
    Column(Modifier.weight(1f)) {
        Text(if (tile.item.isNote) tile.item.kind else tile.item.name, color = skin.ink, fontSize = 15.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (tile.item.comment.isNotEmpty()) Text(tile.caption, color = skin.ink, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text((if (tile.category.isEmpty()) "" else tile.category + ", ") + Words.size(tile.item.size) + ", " + Words.date(tile.item.created), color = skin.sub, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    if (tile.item.seconds > 0) Text(Words.length(tile.item.seconds), color = skin.sub, fontSize = 13.sp)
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
