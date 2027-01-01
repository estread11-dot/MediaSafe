package com.mediasafe.app.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.R
import com.mediasafe.app.storage.Section
import com.mediasafe.app.vault.Addresses
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.DocName
import com.mediasafe.app.vault.ItemType
import java.time.LocalDate
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Готовая лента и для какого места она собрана. */
private class Laid(val place: Any, val rows: List<FeedRow>, val tiles: List<Tile>)

/** Что известно об отправке: по этому у сообщений стоят часики или галочки. */
class Fates(private val find: (Tile) -> Fate) {
    fun of(tile: Tile) = find(tile)

    /** В альбоме видно, что ушло ещё не всё. */
    fun worst(tiles: List<Tile>): Fate = tiles.map(::of).let { all -> all.firstOrNull { it == Fate.Refused } ?: all.firstOrNull { it != Fate.Stored } ?: Fate.Stored }
}

@Composable
fun rememberFates(model: AppModel, archives: List<Archive>): Fates {
    val outbox by model.engine.outbox.state.collectAsStateWithLifecycle()
    val view by model.engine.uploader.view.collectAsStateWithLifecycle()
    val refused by model.engine.uploader.refused.collectAsStateWithLifecycle()
    val waiting = remember(outbox) { outbox.flatMap { shipment -> shipment.files.mapNotNull { DocName.parse(it.name)?.id?.to(shipment) } }.toMap() }
    val files = remember(archives) { archives.associate { it.chatId to it.files } }
    return remember(waiting, view, refused, files) { Fates { model.fateOf(it, waiting, view, refused.keys, files[it.chatId].orEmpty()) } }
}

/**
 * Лента, как в канале Telegram: старое вверху, новое внизу. В группе и среди найденного над сообщением видно, из какой оно
 * категории, а внутри самой категории это и так понятно. Список перевёрнут, поэтому открывается он сразу на самом новом и
 * сам держится за низ.
 *
 * @param insets сколько места сверху и снизу занимают плавающие плашки: лента проходит под ними.
 */
@Composable
fun FeedList(model: AppModel, archives: List<Archive>, chatId: Long?, category: String?, section: Section, insets: PaddingValues, modifier: Modifier = Modifier) {
    val search = model.search.orEmpty()
    val today = LocalDate.now()
    val options by model.engine.options.state.collectAsStateWithLifecycle()
    val grouped = options.groupPictures
    val laid by produceState<Laid?>(null, archives, chatId, category, section, search, grouped, today) {
        value = withContext(Dispatchers.Default) {
            val whole = search.isBlank()
            val tiles = Shelves.find(archives, chatId.takeIf { whole }, category.takeIf { whole }, search, if (whole) section else Section.ALL, today)
            Laid(listOf(chatId, category, section, search), Feed.lay(tiles, grouped, today).asReversed(), tiles)
        }
    }
    val fates = rememberFates(model, archives)
    val shown = laid
    val state = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current

    // Кто стоит внизу, тот и дальше видит самое новое. Кто листает старое, того новое не сбивает.
    var stick by remember { mutableStateOf(true) }
    var place by remember { mutableStateOf<Any?>(null) }
    fun isLow() = state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset < 80
    LaunchedEffect(state) { snapshotFlow { state.isScrollInProgress }.collect { going -> if (!going) stick = isLow() } }
    // Снимки собрали в альбомы или разложили по одному: нижнее сообщение на экране должно остаться тем же.
    var kept by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(grouped) { kept = shown?.rows?.drop(state.firstVisibleItemIndex)?.firstNotNullOfOrNull { (it as? FeedRow.Message)?.tiles?.last()?.key } }
    LaunchedEffect(shown) {
        if (shown == null || shown.rows.isEmpty()) return@LaunchedEffect
        val same = kept?.let { key -> shown.rows.indexOfFirst { row -> row is FeedRow.Message && row.tiles.any { it.key == key } } } ?: -1
        kept = null
        if (place != shown.place || stick) state.scrollToItem(0) else if (same >= 0) state.scrollToItem(same)
        place = shown.place
    }

    // Вернулись из сведений: лента стоит там же, где её оставили. Место ставится до первого кадра, иначе мелькнул бы низ.
    DisposableEffect(shown?.place) {
        val back = model.anchor?.takeIf { it.place == shown?.place }
        val index = shown?.rows.orEmpty().indexOfFirst { it.key == back?.key }
        if (back != null && index >= 0) {
            place = back.place
            stick = false
            state.requestScrollToItem(index, back.offset)
        }
        if (shown != null) model.anchor = null
        onDispose {}
    }
    val latest by rememberUpdatedState(shown)
    DisposableEffect(state) {
        onDispose {
            // Из камеры возвращаются к новым снимкам, а из списка чатов к самому новому.
            val isCovered = model.screens.last().let { it is Screen.Info || it == Screen.Papers }
            val low = latest?.takeIf { isCovered && !stick }?.rows?.getOrNull(state.firstVisibleItemIndex)
            model.anchor = low?.let { Anchor(latest!!.place, it.key, state.firstVisibleItemScrollOffset) }
        }
    }

    // Из календаря или поиска.
    var found by remember { mutableStateOf<String?>(null) }
    val leap = model.leap
    LaunchedEffect(leap, shown) {
        if (leap == null || shown == null || shown.rows.isEmpty()) return@LaunchedEffect
        val index = when (leap) {
            is Leap.ToDay -> shown.rows.size - 1 - Feed.placeOf(shown.rows.asReversed(), leap.day)
            is Leap.ToItem -> shown.rows.indexOfFirst { row -> row is FeedRow.Message && row.tiles.any { it.key == leap.key } }
        }
        if (index !in shown.rows.indices) return@LaunchedEffect
        stick = false
        // Список растёт снизу вверх, поэтому нужная строка отодвигается от низа: дата почти под самую шапку, а материал
        // так, чтобы картинка была видна целиком.
        val room = snapshotFlow { state.layoutInfo.run { viewportSize.height - beforeContentPadding - afterContentPadding } }.first { it > 0 }
        state.scrollToItem(index, if (leap is Leap.ToDay) with(density) { 44.dp.roundToPx() } - room else -room / 4)
        model.leap = null
        found = (leap as? Leap.ToItem)?.let { shown.rows[index].key }
        if (found != null) scope.launch {
            delay(1800)
            found = null
        }
    }

    val bounds = remember { HashMap<String, LayoutCoordinates>() }
    val share = rememberShare(model)
    var lifted by remember { mutableStateOf(false) }
    Videos(model, state, shown, bounds)
    BoxWithConstraints(modifier.fillMaxSize()) {
        FeedBack(model)
        val tall = with(density) { LocalWindowInfo.current.containerSize.height.toDp() }
        val bars = insets.calculateTopPadding() + insets.calculateBottomPadding()
        val room = remember(maxWidth, tall, bars) { Feed.room(maxWidth.value, tall.value, bars.value) }
        if (shown == null) return@BoxWithConstraints
        if (shown.rows.isEmpty()) return@BoxWithConstraints Empty(model, archives, chatId, section, search)
        val inOrder = remember(shown) { shown.rows.asReversed().filterIsInstance<FeedRow.Message>().flatMap { it.tiles } }
        // Название самой группы стоит наверху. Повторять его нужно, только если нашлось сразу в нескольких.
        fun nameOf(tile: Tile) = when {
            category != null && search.isBlank() -> ""
            tile.category.isNotEmpty() -> tile.category
            search.isNotBlank() && archives.size > 1 -> archives.firstOrNull { it.chatId == tile.chatId }?.title.orEmpty()
            else -> ""
        }
        val (above, below) = insets.calculateTopPadding() to insets.calculateBottomPadding()
        LazyColumn(Modifier.fillMaxSize(), state, PaddingValues(top = above + 6.dp, bottom = below + 4.dp), reverseLayout = true) {
            items(shown.rows, key = { it.key }, contentType = { row -> (row as? FeedRow.Message)?.isPicture }) { row ->
                when (row) {
                    is FeedRow.Day -> Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), Alignment.Center) { DayPill(model, row.text) { model.ask(Dialog.Calendar(shown.tiles, row.day)) } }
                    is FeedRow.Message -> MessageBox(model, row, nameOf(row.tiles[0]), room, options.textSize, fates, bounds, row.key == found, inOrder, share)
                }
            }
        }
        if (above > 0.dp) FeedEdges(model, above, below)
        Lift(state, insets) { held ->
            lifted = held
            if (!held) stick = isLow()
        }
        FloatingDay(model, state, shown, lifted, Modifier.align(Alignment.TopCenter).padding(top = above))
        val low by remember { derivedStateOf { state.firstVisibleItemIndex > 1 } }
        AnimatedVisibility(low, Modifier.align(Alignment.BottomEnd).padding(end = 28.dp, bottom = below + 10.dp), fadeIn(), fadeOut()) {
            RoundAction(R.drawable.ic_down, "К самому новому", tint = skin.sub) { scope.launch { stick = true; state.scrollToItem(0) } }
        }
    }
}

/** Что делает круглая кнопка рядом с сообщением: сохраняет обычную копию, а у текста копирует его. */
@Composable
private fun rememberShare(model: AppModel): (List<Tile>) -> Unit {
    val context = LocalContext.current
    var wanted by remember { mutableStateOf(emptyList<Tile>()) }
    val file = rememberLauncherForActivityResult(CreateNamed) { uri -> wanted.firstOrNull()?.let { tile -> if (uri != null) SavePlace(context).file(model, tile.item, tile.chatId, uri) } }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree -> if (tree != null && wanted.isNotEmpty()) SavePlace(context).folder(model, wanted.map { it.item }, wanted[0].chatId, tree) }
    return { tiles ->
        wanted = tiles
        if (tiles[0].item.isNote) model.copyText(tiles) else {
            model.app.goingAway()
            if (tiles.size == 1) file.launch(tiles[0].item.mime to tiles[0].item.name) else folder.launch(null)
        }
    }
}

/** Спрашивает, куда положить файл. Вид файла известен только в момент нажатия. */
private object CreateNamed : ActivityResultContract<Pair<String, String>, Uri?>() {
    override fun createIntent(context: Context, input: Pair<String, String>) = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(input.first).putExtra(Intent.EXTRA_TITLE, input.second)
    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = intent.takeIf { resultCode == Activity.RESULT_OK }?.data
}

/** Видео играют, когда лента остановилась. */
@Composable
private fun Videos(model: AppModel, state: LazyListState, shown: Laid?, bounds: HashMap<String, LayoutCoordinates>) {
    val videos = model.videos
    val options by model.engine.options.state.collectAsStateWithLifecycle()
    var visible by remember { mutableStateOf(false) }
    LifecycleStartEffect(Unit) {
        visible = true
        onStopOrDispose {
            visible = false
            videos.stop()
        }
    }
    val busy = model.viewing != null || !visible || options.hideVideos
    // Пока шифруются новые файлы, лента бежит, и каждое добавленное видео начинало бы играть. Новые ждут конца.
    val importing by remember { model.engine.importer.view.map { it != null }.distinctUntilChanged() }.collectAsStateWithLifecycle(false)
    LaunchedEffect(shown, busy, options.feedVideo, importing) {
        if (busy) return@LaunchedEffect videos.stop()
        val tiles = shown?.tiles.orEmpty().filter { it.item.type == ItemType.VIDEO }.associateBy { it.key }
        bounds.keys.retainAll(tiles.keys)
        snapshotFlow { state.isScrollInProgress to state.layoutInfo.visibleItemsInfo.map { it.key to it.offset } }.collect { (going, _) ->
            if (going) return@collect
            delay(150)
            if (state.isScrollInProgress) return@collect
            val middle = state.layoutInfo.viewportSize.height / 2
            val seen = bounds.filterValues { it.isAttached }.mapNotNull { (key, place) ->
                val part = place.boundsInWindow()
                if (part.height < place.size.height * 0.6f || part.height <= 0) null else tiles[key]?.let { it to abs(part.center.y - middle) }
            }
            videos.show(seen.sortedBy { it.second }.map { it.first }, hold = importing)
        }
    }
}

@Composable
private fun BoxScope.Empty(model: AppModel, archives: List<Archive>, chatId: Long?, section: Section, search: String) {
    val complete = chatId == null || archives.firstOrNull { it.chatId == chatId }?.isComplete != false
    Column(Modifier.align(Alignment.Center).padding(36.dp).background(pillColor(model), RoundedCornerShape(18.dp)).padding(26.dp, 22.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
        Logo(72.dp)
        Text(
            when {
                search.isNotBlank() -> "Ничего не нашлось"
                !complete -> "Читаю каталог…"
                section != Section.ALL -> "В разделе «${section.title}» здесь пока пусто."
                else -> "Здесь пока пусто.\nНапишите сообщение, добавьте файлы или снимите что-нибудь камерой."
            },
            color = Color.White, fontSize = 15.sp, lineHeight = 20.sp, textAlign = TextAlign.Center,
        )
    }
}

/** Дата: нажатие открывает календарь. */
@Composable
private fun DayPill(model: AppModel, text: String, onClick: () -> Unit) = Text(
    text, Modifier.clip(CircleShape).background(pillColor(model)).clickable(onClickLabel = "Открыть календарь", role = Role.Button, onClick = onClick).padding(12.dp, 4.dp), color = Color.White, fontSize = 13.5.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium,
)

/** Дата верхнего сообщения. Видна, пока листают, и ещё немного после. */
@Composable
private fun FloatingDay(model: AppModel, state: LazyListState, shown: Laid, lifted: Boolean, modifier: Modifier) {
    // Верхнее сообщение — то, что выглядывает из-под шапки, а не то, что целиком за ней.
    val top by remember(shown) { derivedStateOf { state.layoutInfo.run { visibleItemsInfo.lastOrNull { it.offset < viewportEndOffset - afterContentPadding } }?.index?.let(shown.rows::getOrNull) } }
    var recent by remember { mutableStateOf(false) }
    LaunchedEffect(state.isScrollInProgress, lifted) {
        if (state.isScrollInProgress || lifted) recent = true else {
            delay(1400)
            recent = false
        }
    }
    val day = top?.takeIf { it is FeedRow.Message }?.day
    AnimatedVisibility(recent && day != null, modifier.padding(top = 8.dp), fadeIn(), fadeOut()) { if (day != null) DayPill(model, Words.day(day)) { model.ask(Dialog.Calendar(shown.tiles, day)) } }
}

/**
 * Сообщение, как в канале: белое, слева, с круглой кнопкой сбоку.
 *
 * @param name что написать над ним. Пусто, если называть нечего.
 */
@Composable
private fun MessageBox(model: AppModel, row: FeedRow.Message, name: String, room: Feed.Room, textSize: Int, fates: Fates, bounds: HashMap<String, LayoutCoordinates>, found: Boolean, all: List<Tile>, share: (List<Tile>) -> Unit) {
    val glow by animateColorAsState(if (found) skin.accent.copy(alpha = 0.3f) else Color.Transparent, label = "found")
    val bubble = skin.bubble
    val first = row.tiles[0]
    Row(Modifier.fillMaxWidth().background(glow).padding(start = 3.dp, top = 3.dp, bottom = 3.dp), verticalAlignment = Alignment.Bottom) {
        // Хвостик, как у сообщений Telegram. У картинки без подписи его нет.
        val bare = row.isPicture && first.item.comment.isEmpty()
        Canvas(Modifier.size(8.dp, 13.dp)) {
            if (!bare) drawPath(Path().apply {
                moveTo(size.width, 0f)
                lineTo(size.width, size.height)
                lineTo(0f, size.height)
                cubicTo(size.width * 0.55f, size.height * 0.92f, size.width * 0.92f, size.height * 0.5f, size.width, 0f)
                close()
            }, bubble)
        }
        Column(Modifier.clip(RoundedCornerShape(17.dp, 17.dp, 17.dp, if (bare) 17.dp else 0.dp)).background(bubble)) {
            val layout = if (row.isPicture) remember(row.tiles, room) { Mosaic.lay(row.tiles.map { it.ratio }, room.picture, room.height) } else null
            val widest = room.text.dp
            if (name.isEmpty()) Spacer(Modifier.height(if (row.isPicture) 0.dp else 7.dp)) else Text(
                name, Modifier.then(if (layout != null) Modifier.width(layout.width.dp) else Modifier.widthIn(max = widest)).padding(12.dp, 6.dp, 12.dp, if (row.isPicture) 6.dp else 1.dp),
                color = if (first.category.isEmpty()) inkOf(first.chatId) else inkOf(first.item.category), fontSize = 14.5.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            when {
                layout != null -> Pictures(model, row, layout, textSize, fates, bounds, all)
                row.isNote -> NoteText(model, row, widest, textSize, fates)
                else -> Plain(model, row, widest, textSize, fates, all)
            }
        }
        if (model.picked.isEmpty()) Box(
            Modifier.padding(start = 7.dp).size(35.dp).clip(CircleShape).background(pillColor(model)).clickable(role = Role.Button) { share(row.tiles) }, Alignment.Center,
        ) { Icon(painterResource(if (row.isNote) R.drawable.ic_copy else R.drawable.ic_save), if (row.isNote) "Скопировать текст" else "Сохранить обычную копию", Modifier.size(19.dp), Color.White) }
    }
}

@Composable
private fun Pictures(model: AppModel, row: FeedRow.Message, layout: Mosaic.Layout, textSize: Int, fates: Fates, bounds: HashMap<String, LayoutCoordinates>, all: List<Tile>) {
    val caption = row.tiles[0].item.comment
    Box(Modifier.size(layout.width.dp, layout.height.dp)) {
        row.tiles.forEachIndexed { i, tile ->
            val place = layout.places[i]
            // Одиночный снимок и пара в ряду достаточно крупные, чтобы показать их резче миниатюры. Одиночный виден целиком.
            val whole = row.tiles.size == 1 && abs(place.width / place.height - tile.ratio) > 0.03f * tile.ratio
            PictureTile(model, tile, fates.of(tile), Modifier.offset(place.x.dp, place.y.dp).size(place.width.dp, place.height.dp), place.width > 130, whole, bounds, all)
        }
        if (caption.isEmpty()) Row(Modifier.align(Alignment.BottomEnd).padding(7.dp).background(Color(0x73000000), CircleShape).padding(8.dp, 2.dp), verticalAlignment = Alignment.CenterVertically) { TimeMark(row.time, fates.worst(row.tiles), Color.White) }
    }
    if (caption.isNotEmpty()) TimedText(caption, textSize, row.time, fates.worst(row.tiles), Modifier.width(layout.width.dp).padding(12.dp, 6.dp, 10.dp, 7.dp), rememberOpener(model)) { model.toggle(row.tiles[0]) }
}

/** Открывает ссылку в браузере. Пока что-то выбирают, нажатия отмечают, а не открывают. */
@Composable
fun rememberOpener(model: AppModel): ((String) -> Unit)? {
    val context = LocalContext.current
    return if (model.picked.isEmpty()) { url -> if (!openSite(context, url)) model.notice = "Открыть ссылку нечем: на телефоне нет браузера." } else null
}

fun openSite(context: Context, url: String): Boolean = try {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
    true
} catch (_: ActivityNotFoundException) {
    false
}

/**
 * Текст, а в конце последней строки время. Если там тесно, время уходит на строку ниже.
 *
 * @param open открыть ссылку. Null, если нажатия сейчас нужны для другого.
 * @param hold долгое нажатие на ссылку: то же, что и на само сообщение.
 */
@Composable
fun TimedText(text: String, size: Int, time: String, fate: Fate, modifier: Modifier, open: ((String) -> Unit)? = null, hold: () -> Unit = {}) {
    // Место для времени держит пустая вставка в самом конце текста, а само время лежит поверх неё. Крупные буквы Android
    // увеличивает слабее мелких, поэтому ширина считается от размера самих цифр.
    val room = with(LocalDensity.current) { (12.sp.toPx() * 2.8f + 25.dp.toPx()).toSp() }
    val link = skin.link
    val addresses = remember(text) { Addresses.find(text) }
    val placed = remember { arrayOfNulls<TextLayoutResult>(1) }
    val whole = remember(text, link, open != null) {
        buildAnnotatedString {
            append(text)
            for (address in addresses) {
                val style = SpanStyle(color = link)
                if (open == null) addStyle(style, address.start, address.end)
                else addLink(LinkAnnotation.Clickable(address.url, TextLinkStyles(style)) { open(address.url) }, address.start, address.end)
            }
            appendInlineContent("time", " ")
        }
    }
    Box(modifier) {
        Text(
            whole, if (addresses.isEmpty()) Modifier else Modifier.holdLink({ at -> placed[0]?.getOffsetForPosition(at)?.let { letter -> addresses.any { letter in it.start..it.end } } == true }, hold),
            color = skin.ink, fontSize = size.sp, lineHeight = (size * 1.3f).sp, onTextLayout = { placed[0] = it },
            inlineContent = remember(room) { mapOf("time" to InlineTextContent(Placeholder(room, 13.sp, PlaceholderVerticalAlign.TextBottom)) {}) },
        )
        Row(Modifier.align(Alignment.BottomEnd), verticalAlignment = Alignment.CenterVertically) { TimeMark(time, fate, skin.sub) }
    }
}

/** Долгое нажатие на ссылку. Сама она знает только короткое, и без этого открылся бы браузер. */
@Composable
private fun Modifier.holdLink(isLink: (Offset) -> Boolean, hold: () -> Unit): Modifier {
    val over by rememberUpdatedState(isLink)
    val held by rememberUpdatedState(hold)
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (!over(down.position)) return@awaitEachGesture
            // Палец подняли или повели в сторону раньше: это обычное нажатие или прокрутка.
            val short = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                do {
                    val finger = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id }
                } while (finger != null && finger.pressed && (finger.position - down.position).getDistance() < viewConfiguration.touchSlop)
            }
            if (short != null) return@awaitEachGesture
            held()
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
        }
    }
}

/** Текстовое сообщение. Нажатие открывает то же меню, что и в Telegram. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NoteText(model: AppModel, row: FeedRow.Message, widest: Dp, textSize: Int, fates: Fates) {
    val tile = row.tiles[0]
    val chosen = model.picked.containsKey(tile.key)
    var menu by remember { mutableStateOf(false) }
    Box {
        TimedText(
            tile.item.comment.ifEmpty { tile.item.name }, textSize, row.time, fates.of(tile),
            Modifier.widthIn(min = 96.dp, max = widest).combinedClickable(onLongClick = { model.toggle(tile) }) { if (model.picked.isEmpty()) menu = true else model.toggle(tile) }
                .background(if (chosen) Color(0x3340A7E3) else Color.Transparent).padding(12.dp, 0.dp, 10.dp, 7.dp).semantics { selected = chosen },
            rememberOpener(model),
        ) { model.toggle(tile) }
        DropdownMenu(menu, { menu = false }) {
            @Composable
            fun line(icon: Int, text: String, ink: Color = skin.ink, work: () -> Unit) = DropdownMenuItem({ Text(text, color = ink) }, { menu = false; work() }, leadingIcon = { Icon(painterResource(icon), null, Modifier.size(22.dp), if (ink == skin.ink) skin.sub else ink) })
            line(R.drawable.ic_copy, "Скопировать") { model.copyText(listOf(tile)) }
            line(R.drawable.ic_edit, "Изменить") { model.ask(Dialog.Edit(tile)) }
            line(R.drawable.ic_folder, "Переместить") { model.ask(Dialog.Move(listOf(tile))) }
            line(R.drawable.ic_check, "Выбрать") { model.toggle(tile) }
            line(R.drawable.ic_delete, "Удалить", skin.red) { model.askToDelete(listOf(tile)) }
        }
    }
}

/** Время и галочки: в Telegram, ждёт отправки или не принято. */
@Composable
private fun TimeMark(time: String, fate: Fate, color: Color) {
    Text(time, Modifier.padding(end = 4.dp), color = color, fontSize = 12.sp, lineHeight = 16.sp)
    val (icon, label) = when (fate) {
        Fate.Stored -> R.drawable.ic_ticks to "В Telegram"
        Fate.Waiting -> R.drawable.ic_clock to "Ждёт отправки"
        is Fate.Sending -> R.drawable.ic_clock to "Отправляется"
        Fate.Refused -> R.drawable.ic_warning to "Telegram не принял"
        Fate.Missing -> R.drawable.ic_warning to "Файла пока нет в Telegram"
    }
    Icon(painterResource(icon), label, Modifier.size(if (fate == Fate.Stored) 16.dp else 13.dp), if (fate == Fate.Refused) skin.red else color)
}

@Composable
fun rememberThumb(model: AppModel, tile: Tile): ImageBitmap? {
    if (tile.item.thumb == 0 || isVeiled(model, tile)) return null
    val picture by produceState(model.thumbNow(tile.held.file), tile.held.file) { if (value == null) value = model.thumb(tile.chatId, tile.held.file) }
    return picture
}

/** Снимок, который уже лежит на телефоне, показывается резче миниатюры. Ради этого ничего не скачивается. */
@Composable
private fun rememberSharp(model: AppModel, tile: Tile): ImageBitmap? {
    if (tile.item.type != ItemType.PHOTO) return null
    val picture by produceState(model.sharpNow(tile), tile.key) {
        // Пока ленту быстро листают, крупные снимки не нужны.
        if (value == null) {
            delay(220)
            value = model.sharp(tile)
        }
    }
    return picture
}

/** Размытая копия миниатюры: она закрывает место по бокам снимка, который не дотягивается до краёв. */
@Composable
private fun rememberBlurred(model: AppModel, tile: Tile): ImageBitmap? {
    val thumb = rememberThumb(model, tile) ?: return null
    val key = "blur/${tile.held.file}"
    val picture by produceState(model.thumbNow(key), key, thumb) { if (value == null) value = model.blurred(key, thumb) }
    return picture
}

/** @param whole показать целиком, а место вокруг закрыть размытым фоном. Иначе края чуть обрезаются. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PictureTile(model: AppModel, tile: Tile, fate: Fate, modifier: Modifier, large: Boolean, whole: Boolean, bounds: HashMap<String, LayoutCoordinates>, all: List<Tile>) = Box(
    modifier.background(skin.tile).combinedClickable(onLongClick = { model.toggle(tile) }) { model.press(tile, all) }.semantics { contentDescription = tile.item.name; selected = model.picked.containsKey(tile.key) },
    Alignment.Center,
) {
    val picture = (if (large) rememberSharp(model, tile) else null) ?: rememberThumb(model, tile)
    if (whole) rememberBlurred(model, tile)?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, colorFilter = ColorFilter.tint(Color(0x26000000), BlendMode.SrcAtop)) }
    if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = if (whole) ContentScale.Fit else ContentScale.Crop)
    if (isVeiled(model, tile)) Veil()
    if (tile.item.type == ItemType.VIDEO) {
        val movie = model.videos.playing[tile.key]
        Box(Modifier.fillMaxSize().onGloballyPositioned { bounds[tile.key] = it })
        if (movie != null) MiniVideo(model.videos, tile, movie, whole)
        if (movie?.hasFrame != true) {
            if (fate == Fate.Stored) Box(Modifier.size(46.dp).background(Color(0x73000000), CircleShape), Alignment.Center) { Icon(painterResource(R.drawable.ic_play), null, Modifier.size(28.dp), Color.White) }
            if (movie == null) Text(Words.length(tile.item.seconds), Modifier.align(Alignment.TopStart).padding(6.dp).background(Color(0x73000000), CircleShape).padding(8.dp, 2.dp), color = Color.White, fontSize = 12.sp, lineHeight = 16.sp)
        }
    }
    TrustMark(model, tile, Modifier.align(Alignment.BottomStart).padding(7.dp))
    Mark(fate, 46)
    Picking(model, tile)
}

/** Отметка выбранного. Пустой кружок виден, когда уже что-то выбирают. */
@Composable
private fun BoxScope.Picking(model: AppModel, tile: Tile) {
    if (model.picked.isEmpty()) return
    val chosen = model.picked.containsKey(tile.key)
    if (chosen) Box(Modifier.fillMaxSize().background(Color(0x4040A7E3)))
    Box(Modifier.align(Alignment.TopEnd).padding(7.dp).size(23.dp).background(if (chosen) skin.accent else Color(0x40000000), CircleShape).border(1.6.dp, Color.White, CircleShape), Alignment.Center) { if (chosen) Icon(painterResource(R.drawable.ic_check), null, Modifier.size(14.dp), Color.White) }
}

/** Звук или другой файл: кружок, название и размер. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Plain(model: AppModel, row: FeedRow.Message, widest: Dp, textSize: Int, fates: Fates, all: List<Tile>) {
    val tile = row.tiles[0]
    val fate = fates.of(tile)
    val music by model.app.music.view.collectAsStateWithLifecycle()
    val isCurrent = music?.song?.key == tile.key
    val isPlaying = isCurrent && music?.isPlaying == true
    val chosen = model.picked.containsKey(tile.key)
    Row(
        Modifier.widthIn(min = 220.dp, max = widest).combinedClickable(onLongClick = { model.toggle(tile) }) { model.press(tile, all) }.background(if (chosen) Color(0x3340A7E3) else Color.Transparent).padding(start = 11.dp, end = 10.dp, top = 5.dp, bottom = 7.dp).semantics { selected = chosen },
    ) {
        Box(Modifier.size(48.dp).background(skin.accent, CircleShape), Alignment.Center) {
            val icon = if (chosen) R.drawable.ic_check else if (tile.item.type != ItemType.AUDIO) tile.item.icon else if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
            if (fate == Fate.Stored || chosen || isCurrent) Icon(painterResource(icon), if (isPlaying) "Пауза" else null, Modifier.size(26.dp), Color.White) else Mark(fate, 48)
        }
        Column(Modifier.weight(1f, fill = false).padding(start = 11.dp)) {
            Text(tile.title, color = if (isCurrent) skin.link else skin.ink, fontSize = textSize.sp, lineHeight = (textSize * 1.28f).sp, fontWeight = FontWeight.Medium, maxLines = 3, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text((if (tile.item.seconds > 0) Words.length(tile.item.seconds) + ", " else "") + Words.size(tile.item.size), Modifier.weight(1f, fill = false).padding(end = 16.dp), color = skin.sub, fontSize = 13.5.sp, lineHeight = 18.sp, maxLines = 1)
                TimeMark(row.time, fate, skin.sub)
            }
        }
    }
}
