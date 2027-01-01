package com.mediasafe.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.R
import com.mediasafe.app.storage.Section
import com.mediasafe.app.storage.SortBy
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.work.ReserveView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.max


/** Высота плашки с вкладками вместе с местом вокруг неё. */
private val TABS = 60.dp

/** Высота верхней строки с кнопками. */
private val BAR = 58.dp

/** Сведения занимают первые две строки сетки, а дальше идёт то, что во вкладке. */
private const val HEAD = 2

/**
 * Сведения о группе или категории, как профиль чата в Telegram: сверху логотип и кнопки, под ними вкладки «Медиа»,
 * «Файлы», «Ссылки». Когда листают, вкладки прилипают под названием.
 */
@Composable
fun InfoScreen(model: AppModel, archives: List<Archive>, place: Screen.Info) {
    val archive = archives.firstOrNull { it.chatId == place.chatId } ?: return LaunchedEffect(Unit) { model.back() }.let { }
    val category = place.category
    val held = category?.let(archive.categories::get)
    if (category != null && category.isNotEmpty() && held?.card?.gone != false) return LaunchedEffect(Unit) { model.back() }.let { }
    val options by model.engine.options.state.collectAsStateWithLifecycle()
    val contents by produceState<Contents?>(null, archive, category, options.sort, options.sortBackwards) {
        value = withContext(Dispatchers.Default) { Contents.of(archive, category, options.sort, options.sortBackwards) }
    }
    val shown = contents
    var chosen by rememberSaveable(place.chatId, category) { mutableStateOf(InfoTab.MEDIA) }
    val tab = shown?.run { chosen.takeIf { it in tabs } ?: tabs.firstOrNull() }
    val fates = rememberFates(model, archives)
    val state = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val title = if (category == null) archive.title else held?.card?.name ?: "Без категории"
    val above = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val below = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val pinned = with(density) { (above + BAR).roundToPx() }
    val columns = columnsOfWindow()

    // Где сейчас вкладки: на своём месте в сетке или уже прилипли под шапкой.
    val tabsAt by remember(state, pinned) { derivedStateOf { max(pinned, state.itemAt("tabs") ?: if (state.firstVisibleItemIndex >= HEAD - 1) pinned else Int.MAX_VALUE) } }
    val isPinned by remember { derivedStateOf { tabsAt == pinned } }
    // Большое название уехало под шапку, и на его место приходит маленькое.
    val gone by remember(state) { derivedStateOf { state.itemAt("head")?.let { with(density) { ((-it).toDp() - 96.dp) / 36.dp }.coerceIn(0f, 1f) } ?: if (state.firstVisibleItemIndex > 0) 1f else 0f } }

    fun turn(to: InfoTab) {
        chosen = to
        // Вкладки уже наверху: новая открывается с начала, а сами они остаются на месте.
        if (isPinned) scope.launch { state.scrollToItem(HEAD - 1, -pinned) }
    }

    StatusIcons(!skin.dark, !skin.dark)
    Box(Modifier.fillMaxSize().background(skin.ground).swipes(shown?.tabs.orEmpty(), tab, ::turn)) {
        LazyVerticalGrid(
            GridCells.Fixed(columns), Modifier.fillMaxSize(), state, PaddingValues(bottom = below + 24.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(if (tab == InfoTab.MEDIA) 2.dp else 0.dp),
        ) {
            item("head", { GridItemSpan(maxLineSpan) }) { Head(model, archives, archive, category, title, above, { 1 - gone }) }
            item("tabs", { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(if (tab == null) 0.dp else TABS)) }
            if (shown != null && tab == InfoTab.LINKS) itemsIndexed(shown.links, { _, row -> row.key }, { _, _ -> GridItemSpan(maxLineSpan) }, { _, _ -> tab }) { i, row -> LinkLine(model, row, i == 0, i == shown.links.lastIndex) }
            else if (shown != null && tab != null) {
                val tiles = shown.of(tab)
                itemsIndexed(tiles, { _, tile -> tile.key }, { _, _ -> GridItemSpan(if (tab == InfoTab.MEDIA) 1 else maxLineSpan) }, { _, _ -> tab }) { i, tile ->
                    if (tab == InfoTab.MEDIA) MediaTile(model, tile, fates.of(tile), cornerOf(i, tiles.size, columns)) { model.press(tile, tiles) }
                    else FileLine(model, tile, fates.of(tile), i == 0, i == tiles.lastIndex) { if (tile.item.isNote && model.picked.isEmpty()) model.showInFeed(tile) else model.press(tile, tiles) }
                }
            }
        }
        if (shown != null && shown.tabs.isEmpty()) Text(
            if (archive.isComplete) "Здесь пока пусто" else "Читаю каталог…", Modifier.align(Alignment.BottomCenter).padding(bottom = below + 90.dp), color = skin.sub, fontSize = 15.sp,
        )

        // Плитки под шапкой гаснут, иначе за ними ничего не разобрать.
        if (gone > 0) Box(
            Modifier.fillMaxWidth().height(above + BAR + if (isPinned) TABS else 14.dp).alpha(gone)
                .background(Brush.verticalGradient(0f to skin.ground, 0.62f to skin.ground.copy(alpha = 0.86f), 1f to skin.ground.copy(alpha = 0f))),
        )
        if (tab != null) Box(Modifier.offset { IntOffset(0, tabsAt) }.fillMaxWidth().height(TABS), Alignment.Center) {
            Row(Modifier.padding(horizontal = 12.dp).floating().horizontalScroll(rememberScrollState()).padding(3.dp)) {
                for (known in shown.tabs) PillTab(known.title, known == tab) { turn(known) }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = above).height(BAR).padding(horizontal = 8.dp), Arrangement.spacedBy(7.dp), Alignment.CenterVertically) {
            if (model.picked.isNotEmpty()) PickedActions(model) else {
                RoundAction(R.drawable.ic_back, "Назад") { model.back() }
                Column(Modifier.weight(1f).alpha(gone), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(title, color = skin.ink, fontSize = 17.5.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (shown != null && tab != null) Text(shown.words(tab), color = skin.sub, fontSize = 13.5.sp, lineHeight = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                InfoMenu(model, archive, category, title, shown?.tabs.orEmpty().isNotEmpty())
            }
        }
        if (shown != null && tab == InfoTab.MEDIA) FloatingMonth(state, shown.of(tab), Modifier.align(Alignment.TopCenter).padding(top = above + BAR + TABS))
        Lift(state, PaddingValues(top = above + BAR, bottom = below + 8.dp), smooth = tab != InfoTab.MEDIA)
    }
}

private fun LazyGridState.itemAt(key: String): Int? = layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }?.offset?.y

/** Провели пальцем вбок: соседняя вкладка, как в Telegram. */
@Composable
private fun Modifier.swipes(tabs: List<InfoTab>, tab: InfoTab?, turn: (InfoTab) -> Unit): Modifier {
    val now by rememberUpdatedState(Triple(tabs, tab, turn))
    return pointerInput(Unit) {
        var way = 0f
        detectHorizontalDragGestures(onDragStart = { way = 0f }, onDragEnd = {
            val (all, current, go) = now
            if (abs(way) > 64.dp.toPx() && current != null) all.getOrNull(all.indexOf(current) + if (way < 0) 1 else -1)?.let(go)
        }) { change, by ->
            way += by
            change.consume()
        }
    }
}

/** Верх сведений: логотип, название, кнопки и кто всё это видит. [name] говорит, насколько видно большое название. */
@Composable
private fun Head(model: AppModel, archives: List<Archive>, archive: Archive, category: String?, title: String, above: androidx.compose.ui.unit.Dp, name: () -> Float) {
    val context = LocalContext.current
    val places by model.engine.places.collectAsStateWithLifecycle()
    val reserves by model.engine.reserve.views.collectAsStateWithLifecycle()
    val total by produceState(0, archive, category) { value = withContext(Dispatchers.Default) { Places.totals(listOf(archive), category = category)[Section.ALL] ?: 0 } }
    val attach = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { model.chosen(it, archive.chatId, category.orEmpty()) }
    val info = places[archive.chatId]
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.padding(24.dp, above + 14.dp, 24.dp, 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (category == null) GroupFace(model, archive, 96.dp) else CategoryFace(model, archive.chatId, archive.categories[category], 96.dp)
            Column(Modifier.alpha(name()), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    title, Modifier.padding(top = 12.dp).semantics { heading() }, color = skin.ink, fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Text(if (total > 0) Words.items(total) else if (archive.isComplete) "пока пусто" else "читаю каталог…", Modifier.padding(top = 1.dp), color = skin.sub, fontSize = 14.5.sp)
            }
        }
        Row(Modifier.padding(12.dp, 0.dp, 12.dp, 6.dp), Arrangement.spacedBy(7.dp)) {
            Shortcut(R.drawable.ic_attach, "Добавить") {
                model.app.goingAway()
                attach.launch(arrayOf("*/*"))
            }
            Shortcut(R.drawable.ic_search, "Поиск") {
                model.show(archive.chatId, category, Section.ALL)
                model.search = ""
            }
            Shortcut(R.drawable.ic_calendar, "Календарь") {
                model.show(archive.chatId, category, Section.ALL)
                model.ask(Dialog.Calendar(Shelves.find(archives, archive.chatId, category, ""), LocalDate.now()))
            }
            Shortcut(R.drawable.ic_open, "Telegram") { if (!Telegram.openGroup(context, archive.chatId)) model.notice = "Приложения Telegram на этом телефоне нет." }
        }
        Card {
            val isOpen = info?.isOpen == true
            val word = if (archive.isChannel) "канал" else "группа"
            val secrecy = when {
                category != null -> "Категория в «${archive.title}»"
                info == null -> if (archive.isChannel) "Канал в Telegram" else "Группа в Telegram"
                isOpen -> if (archive.isChannel) "Открытый канал!" else "Открытая группа!"
                info.members <= 1 -> (if (archive.isChannel) "Закрытый " else "Закрытая ") + word + ", в " + (if (archive.isChannel) "нём" else "ней") + " только вы"
                else -> (if (archive.isChannel) "Закрытый " else "Закрытая ") + word + ", " + Words.members(info.members)
            }
            val note = if (isOpen) "Содержимое зашифровано, но сами файлы видны всем" else if (category == null) "В настоящем Telegram здесь лежит только шифр" else "Название категории в Telegram не видно"
            Fact(secrecy, note, if (isOpen) R.drawable.ic_warning else R.drawable.ic_lock, if (isOpen) skin.red else skin.green, if (isOpen) skin.red else skin.ink)
            if (category == null) {
                val view = reserves[archive.chatId] ?: ReserveView()
                Fact("Страховка от удаления", insuranceState(archive.reserveId != 0L, view), R.drawable.ic_shield, if (archive.reserveId != 0L && !view.isLost) skin.green else skin.sub) { model.ask(Dialog.Insurance) }
            }
        }
    }
}

/** Строка карточки: слова, под ними пояснение, а справа значок, как в профиле Telegram. */
@Composable
private fun Fact(text: String, note: String, icon: Int, tint: Color, ink: Color = skin.ink, onClick: (() -> Unit)? = null) = Row(
    Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier).padding(18.dp, 8.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Text(text, color = ink, fontSize = 16.sp, lineHeight = 21.sp)
        Text(note, color = skin.sub, fontSize = 13.5.sp, lineHeight = 18.sp)
    }
    Icon(painterResource(icon), null, Modifier.size(23.dp), tint)
}

@Composable
private fun RowScope.Shortcut(icon: Int, text: String, onClick: () -> Unit) = Column(
    Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).background(skin.box).clickable(role = Role.Button, onClick = onClick).padding(2.dp, 9.dp), horizontalAlignment = Alignment.CenterHorizontally,
) {
    Icon(painterResource(icon), null, Modifier.size(24.dp), skin.ink)
    Text(text, Modifier.padding(top = 3.dp), color = skin.ink, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1)
}

@Composable
private fun InfoMenu(model: AppModel, archive: Archive, category: String?, title: String, sorts: Boolean) {
    val options by model.engine.options.state.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }

    @Composable
    fun line(icon: Int, text: String, ink: Color = skin.ink, work: () -> Unit) =
        DropdownMenuItem({ Text(text, color = ink) }, { open = false; work() }, leadingIcon = { Icon(painterResource(icon), null, Modifier.size(22.dp), if (ink == skin.ink) skin.sub else ink) })
    Box {
        RoundAction(R.drawable.ic_more, "Меню") { open = true }
        DropdownMenu(open, { open = false }) {
            if (sorts) {
                for ((sort, name) in listOf(SortBy.DATE to "По дате", SortBy.NAME to "По названию", SortBy.SIZE to "По размеру")) DropdownMenuItem(
                    { Text(name) },
                    {
                        open = false
                        // Повторный выбор того же порядка разворачивает его.
                        model.engine.options.update { it.copy(sort = sort, sortBackwards = it.sort == sort && !it.sortBackwards) }
                    },
                    leadingIcon = { if (options.sort == sort) Icon(painterResource(if (options.sortBackwards) R.drawable.ic_up else R.drawable.ic_down), "Выбрано", Modifier.size(22.dp), skin.link) else Box(Modifier.size(22.dp)) },
                )
                HorizontalDivider(color = skin.line)
            }
            val opened by model.engine.trusted.state.collectAsStateWithLifecycle()
            val trust = remember(archive, category, opened) { TrustCount.of(archive, category, opened) }
            if (trust.fresh > 0) line(R.drawable.ic_lock_open, "Доверять всем видео") { model.trustAll(archive.chatId, category) }
            if (trust.opened > 0) line(R.drawable.ic_lock, "Удалить открытые видео (${trust.opened})") { model.eraseOpened(archive.chatId, category) }
            line(R.drawable.ic_add, "Новая категория") { model.askForCategory(archive.chatId) }
            if (category == null) line(R.drawable.ic_close, "Убрать из приложения", skin.red) { model.askToRemoveGroup(archive.chatId, title) }
            else if (category.isNotEmpty()) {
                line(R.drawable.ic_edit, "Название и значок") { model.askToChange(archive.chatId, category) }
                line(R.drawable.ic_close, "Убрать категорию", skin.red) { model.askToRemoveCategory(archive.chatId, category, title) }
            }
        }
    }
}

/** Месяц верхней плитки. Виден, пока листают, и ещё немного после. */
@Composable
private fun FloatingMonth(state: LazyGridState, tiles: List<Tile>, modifier: Modifier) {
    val density = LocalDensity.current
    val top by remember(state, tiles) {
        derivedStateOf {
            val edge = with(density) { (BAR + TABS + 24.dp).toPx() }
            if (state.firstVisibleItemIndex < HEAD - 1) null else state.layoutInfo.visibleItemsInfo.firstOrNull { it.index >= HEAD && it.offset.y + it.size.height > edge }?.let { tiles.getOrNull(it.index - HEAD) }
        }
    }
    var recent by remember { mutableStateOf(false) }
    LaunchedEffect(state.isScrollInProgress) {
        if (state.isScrollInProgress) recent = true else {
            delay(1200)
            recent = false
        }
    }
    val tile = top
    AnimatedVisibility(recent && tile != null, modifier.padding(top = 4.dp), fadeIn(), fadeOut()) {
        if (tile != null) Text(
            Words.month(tile.item.created), Modifier.clip(CircleShape).background(skin.pill).padding(12.dp, 4.dp), color = Color.White, fontSize = 13.5.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold,
        )
    }
}
