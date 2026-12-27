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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.R
import com.mediasafe.app.storage.ShelfView
import com.mediasafe.app.storage.SortBy
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.ItemCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.time.LocalDate

/** Материалы группы: категории вкладками сверху, плитки или список под ними. */
@Composable
fun ShelfScreen(model: AppModel, archives: List<Archive>, place: Screen.Shelf) {
    val archive = archives.firstOrNull { it.chatId == place.chatId } ?: return LaunchedEffect(Unit) { model.back() }.let { }
    val live = archive.liveCategories
    val category = place.category?.takeIf { id -> id.isEmpty() || live.any { it.id == id } }
    val options by model.engine.options.state.collectAsStateWithLifecycle()
    val attach = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { model.chosen(it, archive.chatId, category.orEmpty()) }

    StatusIcons(false, !skin.dark)
    Column(Modifier.fillMaxSize().background(skin.back)) {
        TopBar {
            when {
                model.picked.isNotEmpty() -> PickedActions(model)
                model.search != null -> SearchLine(model)
                else -> {
                    IconAction(R.drawable.ic_back, "Назад") { model.back() }
                    GroupFace(model, archive, 40.dp)
                    BarTitle(archive.title, if (archive.items.isEmpty()) "пусто" else Words.items(archive.items.size), Modifier.weight(1f).padding(start = 12.dp))
                    IconAction(R.drawable.ic_search, "Поиск") { model.search = "" }
                    if (options.view == ShelfView.FEED && archive.items.isNotEmpty()) IconAction(R.drawable.ic_calendar, "Календарь") {
                        model.ask(Dialog.Calendar(Shelves.find(archives, archive.chatId, category, ""), LocalDate.now()))
                    }
                    OrderMenu(model)
                }
            }
        }
        if (model.search == null) Row(Modifier.fillMaxWidth().background(skin.bar).horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp)) {
            Tab("Все", category == null) { model.turnTo(null) }
            for (known in live) Tab(known.name, category == known.id, face = { CategoryFace(model, archive.chatId, archive.categories[known.id], 22.dp) }) { model.turnTo(known.id) }
            if (live.isNotEmpty() && archive.items.values.any { archive.categoryOf(it.card).isEmpty() }) Tab("Без категории", category == "") { model.turnTo("") }
            Tab("+", false, label = "Новая категория") { model.askForCategory(archive.chatId) { model.turnTo(it) } }
        }
        StatusStrip(model)
        MusicStrip(model)
        ShelfItems(model, archives, archive.chatId, category, Modifier.weight(1f))
        // Строка ввода, как в чате: здесь вместо текста файлы.
        Row(Modifier.fillMaxWidth().background(skin.box).windowInsetsPadding(WindowInsets.navigationBars).height(54.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).clickable(role = Role.Button) {
                    model.app.goingAway()
                    attach.launch(arrayOf("*/*"))
                }.height(54.dp).padding(start = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.ic_attach), null, Modifier.size(24.dp), skin.sub)
                Text("Добавить файлы", Modifier.padding(start = 14.dp), color = skin.sub, fontSize = 16.sp)
            }
            IconAction(R.drawable.ic_camera, "Камера", skin.accent) {
                model.aim(archive.chatId, category)
                model.open(Screen.Camera)
            }
        }
    }
}

/** Лента, плитки или строки: что выбрано в меню. */
@Composable
fun ShelfItems(model: AppModel, archives: List<Archive>, chatId: Long?, category: String?, modifier: Modifier = Modifier) {
    val options by model.engine.options.state.collectAsStateWithLifecycle()
    if (options.view == ShelfView.FEED) FeedList(model, archives, chatId, category, modifier) else ShelfGrid(model, archives, chatId, category, modifier)
}

@Composable
private fun Tab(text: String, chosen: Boolean, label: String = text, face: (@Composable () -> Unit)? = null, onClick: () -> Unit) = Column(
    Modifier.clickable(role = Role.Tab, onClick = onClick).semantics {
        selected = chosen
        contentDescription = label
    }.padding(horizontal = 14.dp).height(44.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    Row(Modifier.weight(1f), Arrangement.spacedBy(7.dp), Alignment.CenterVertically) {
        face?.invoke()
        Text(text, color = skin.onBar.copy(alpha = if (chosen) 1f else 0.75f), fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
    Box(Modifier.size(28.dp, 3.dp).background(if (chosen) skin.onBar else Color.Transparent, RoundedCornerShape(2.dp, 2.dp)))
}

@Composable
fun RowScope.SearchLine(model: AppModel) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    IconAction(R.drawable.ic_back, "Закрыть поиск") { model.search = null }
    Box(Modifier.weight(1f).padding(horizontal = 8.dp)) {
        if (model.search.isNullOrEmpty()) Text("Поиск", color = skin.onBar.copy(alpha = 0.7f), fontSize = 17.sp)
        BasicTextField(
            model.search.orEmpty(), { model.search = it }, Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = "Поиск" },
            textStyle = TextStyle(color = skin.onBar, fontSize = 17.sp), singleLine = true, cursorBrush = SolidColor(skin.onBar),
        )
    }
    if (!model.search.isNullOrEmpty()) IconAction(R.drawable.ic_close, "Очистить") { model.search = "" }
}

@Composable
private fun OrderMenu(model: AppModel) {
    val options by model.engine.options.state.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    Box {
        IconAction(R.drawable.ic_more, "Порядок и вид") { open = true }
        DropdownMenu(open, { open = false }) {
            for ((view, icon, title) in listOf(Triple(ShelfView.FEED, R.drawable.ic_feed, "Лентой"), Triple(ShelfView.TILES, R.drawable.ic_grid, "Плитками"), Triple(ShelfView.LIST, R.drawable.ic_list, "Списком"))) DropdownMenuItem(
                { Text(title, color = if (options.view == view) skin.link else skin.ink) }, { open = false; model.engine.options.update { it.copy(view = view) } },
                leadingIcon = { Icon(painterResource(icon), null, Modifier.size(22.dp), if (options.view == view) skin.link else skin.sub) },
            )
            if (options.view == ShelfView.FEED) DropdownMenuItem({ Text("Фон ленты") }, { open = false; model.open(Screen.Papers) }, leadingIcon = { Icon(painterResource(R.drawable.ic_palette), null, Modifier.size(22.dp), skin.sub) })
            // В ленте порядок всегда один: как добавляли.
            if (options.view != ShelfView.FEED) for ((sort, title) in listOf(SortBy.DATE to "По дате", SortBy.NAME to "По названию", SortBy.TYPE to "По типу", SortBy.SIZE to "По размеру")) DropdownMenuItem(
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

@Composable
private fun RowScope.PickedActions(model: AppModel) {
    val context = LocalContext.current
    val tiles = model.picked.values.toList()
    val chatId = tiles.firstOrNull()?.chatId ?: 0
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) SavePlace(context).folder(model, tiles.map { it.item }, chatId, tree)
    }
    IconAction(R.drawable.ic_close, "Снять выбор") { model.picked.clear() }
    BarTitle("${tiles.size}", modifier = Modifier.weight(1f).padding(start = 8.dp))
    if (tiles.size == 1) IconAction(R.drawable.ic_edit, "Сведения и правка") { model.ask(Dialog.Edit(tiles[0])) }
    IconAction(R.drawable.ic_folder, "Переместить в категорию") { model.ask(Dialog.Move(tiles)) }
    IconAction(R.drawable.ic_save, "Сохранить обычные копии") {
        model.app.goingAway()
        folder.launch(null)
    }
    IconAction(R.drawable.ic_delete, "Удалить из Telegram") { model.askToDelete(tiles) }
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
fun ShelfGrid(model: AppModel, archives: List<Archive>, chatId: Long?, category: String?, modifier: Modifier = Modifier) {
    val engine = model.engine
    val options by engine.options.state.collectAsStateWithLifecycle()
    val asList = options.view == ShelfView.LIST
    val fates = rememberFates(model, archives)
    val search = model.search.orEmpty()
    val rows by produceState<List<ShelfRow>?>(null, archives, chatId, category, search, options) {
        value = withContext(Dispatchers.Default) { Shelves.lay(archives, chatId.takeIf { search.isBlank() }, category.takeIf { search.isBlank() }, search, options) }
    }
    val shown = rows ?: return Box(modifier.fillMaxSize())
    val tiles = remember(shown) { shown.filterIsInstance<ShelfRow.Item>().map { it.tile } }
    if (tiles.isEmpty()) return Column(modifier.fillMaxSize().padding(40.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Logo(88.dp)
        val complete = chatId == null || archives.firstOrNull { it.chatId == chatId }?.isComplete != false
        Note(if (search.isNotBlank()) "Ничего не нашлось" else if (!complete) "Читаю каталог…" else "Здесь пока пусто.\nДобавьте файлы или снимите что-нибудь камерой.", Modifier.padding(top = 18.dp), align = TextAlign.Center)
    }
    val state = rememberLazyGridState()
    LaunchedEffect(category, search, options.sort, options.sortBackwards) { state.scrollToItem(0) }
    LazyVerticalGrid(
        if (asList) GridCells.Fixed(1) else GridCells.Adaptive(112.dp), modifier.fillMaxSize(), state, PaddingValues(bottom = 12.dp),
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
        Box(Modifier.size(40.dp).background(skin.accent, CircleShape), Alignment.Center) { Icon(painterResource(tile.item.type.icon), null, Modifier.size(21.dp), Color.White) }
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
        if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) else if (tile.item.thumb == 0) Icon(painterResource(tile.item.type.icon), null, Modifier.size(24.dp), skin.accent)
        Mark(fate, 34)
        if (chosen) Box(Modifier.fillMaxSize().background(Color(0x9940A7E3)), Alignment.Center) { Icon(painterResource(R.drawable.ic_check), null, Modifier.size(24.dp), Color.White) }
    }
    Column(Modifier.weight(1f)) {
        Text(tile.item.name, color = skin.ink, fontSize = 15.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
