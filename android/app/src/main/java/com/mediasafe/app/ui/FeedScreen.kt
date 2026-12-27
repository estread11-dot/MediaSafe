package com.mediasafe.app.ui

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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.R
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.DocName
import com.mediasafe.app.vault.ItemType
import java.time.LocalDate
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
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
 * Лента, как в чате Telegram: старое вверху, новое внизу. Список перевёрнут, поэтому открывается он сразу на
 * самом новом и сам держится за низ.
 */
@Composable
fun FeedList(model: AppModel, archives: List<Archive>, chatId: Long?, category: String?, modifier: Modifier = Modifier) {
    val search = model.search.orEmpty()
    val today = LocalDate.now()
    val laid by produceState<Laid?>(null, archives, chatId, category, search, today) {
        value = withContext(Dispatchers.Default) {
            val tiles = Shelves.find(archives, chatId.takeIf { search.isBlank() }, category.takeIf { search.isBlank() }, search, today)
            Laid(listOf(chatId, category, search), Feed.lay(tiles, named = category == null || search.isNotBlank(), today).asReversed(), tiles)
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
    LaunchedEffect(state) { snapshotFlow { state.isScrollInProgress }.collect { going -> if (!going) stick = state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset < 80 } }
    LaunchedEffect(shown) {
        if (shown == null || shown.rows.isEmpty()) return@LaunchedEffect
        if (place != shown.place || stick) state.scrollToItem(0)
        place = shown.place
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
        // Список растёт снизу вверх, поэтому нужная строка отодвигается от низа почти на весь экран.
        state.scrollToItem(index, with(density) { 44.dp.roundToPx() } - state.layoutInfo.viewportSize.height)
        model.leap = null
        found = (leap as? Leap.ToItem)?.let { shown.rows[index].key }
        if (found != null) scope.launch {
            delay(1800)
            found = null
        }
    }

    val bounds = remember { HashMap<String, LayoutCoordinates>() }
    Videos(model, state, shown, bounds)
    BoxWithConstraints(modifier.fillMaxSize()) {
        FeedBack(model)
        // На повёрнутом телефоне снимок не должен быть выше экрана.
        val tall = with(density) { LocalWindowInfo.current.containerSize.height.toDp() }
        val widest = minOf(maxWidth - 64.dp, tall / 2).coerceIn(200.dp, 400.dp)
        if (shown == null) return@BoxWithConstraints
        if (shown.rows.isEmpty()) return@BoxWithConstraints Empty(model, archives, chatId, search)
        val inOrder = remember(shown) { shown.rows.asReversed().filterIsInstance<FeedRow.Message>().flatMap { it.tiles } }
        LazyColumn(Modifier.fillMaxSize(), state, PaddingValues(top = 40.dp, bottom = 6.dp), reverseLayout = true) {
            items(shown.rows, key = { it.key }, contentType = { row -> (row as? FeedRow.Message)?.isPicture }) { row ->
                when (row) {
                    is FeedRow.Day -> Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), Alignment.Center) { DayPill(model, row.text) { model.ask(Dialog.Calendar(shown.tiles, row.day)) } }
                    is FeedRow.Message -> MessageBox(model, row, widest, fates, bounds, archives, row.key == found, inOrder)
                }
            }
        }
        FloatingDay(model, state, shown, Modifier.align(Alignment.TopCenter))
        val low by remember { derivedStateOf { state.firstVisibleItemIndex > 1 } }
        AnimatedVisibility(low, Modifier.align(Alignment.BottomEnd).padding(12.dp), fadeIn(), fadeOut()) {
            Box(Modifier.shadow(4.dp, CircleShape).size(44.dp).background(skin.box, CircleShape).clip(CircleShape).clickable(role = Role.Button) { scope.launch { stick = true; state.scrollToItem(0) } }, Alignment.Center) {
                Icon(painterResource(R.drawable.ic_down), "К самому новому", Modifier.size(26.dp), skin.sub)
            }
        }
    }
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
private fun BoxScope.Empty(model: AppModel, archives: List<Archive>, chatId: Long?, search: String) {
    val complete = chatId == null || archives.firstOrNull { it.chatId == chatId }?.isComplete != false
    Column(Modifier.align(Alignment.Center).padding(36.dp).background(pillColor(model), RoundedCornerShape(18.dp)).padding(26.dp, 22.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
        Logo(72.dp)
        Text(
            if (search.isNotBlank()) "Ничего не нашлось" else if (!complete) "Читаю каталог…" else "Здесь пока пусто.\nДобавьте файлы или снимите что-нибудь камерой.",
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
private fun FloatingDay(model: AppModel, state: LazyListState, shown: Laid, modifier: Modifier) {
    val top by remember(shown) { derivedStateOf { state.layoutInfo.visibleItemsInfo.lastOrNull()?.index?.let(shown.rows::getOrNull) } }
    var recent by remember { mutableStateOf(false) }
    LaunchedEffect(state.isScrollInProgress) {
        if (state.isScrollInProgress) recent = true else {
            delay(1400)
            recent = false
        }
    }
    val day = top?.takeIf { it is FeedRow.Message }?.day
    AnimatedVisibility(recent && day != null, modifier.padding(top = 8.dp), fadeIn(), fadeOut()) { if (day != null) DayPill(model, Words.day(day)) { model.ask(Dialog.Calendar(shown.tiles, day)) } }
}

@Composable
private fun MessageBox(model: AppModel, row: FeedRow.Message, widest: Dp, fates: Fates, bounds: HashMap<String, LayoutCoordinates>, archives: List<Archive>, found: Boolean, all: List<Tile>) {
    val glow by animateColorAsState(if (found) skin.accent.copy(alpha = 0.3f) else Color.Transparent, label = "found")
    val bubble = skin.bubble
    Row(Modifier.fillMaxWidth().background(glow).padding(top = 1.5.dp, bottom = if (row.isLast) 5.dp else 1.5.dp), Arrangement.End, Alignment.Bottom) {
        Column(Modifier.clip(RoundedCornerShape(15.dp, 15.dp, if (row.isLast) 0.dp else 6.dp, 15.dp)).background(bubble)) {
            if (row.showsName) {
                val first = row.tiles[0]
                val held = archives.firstOrNull { it.chatId == first.chatId }?.categories?.get(first.item.category)
                Row(Modifier.widthIn(max = widest).padding(start = 9.dp, end = 12.dp, top = 6.dp, bottom = 3.dp), Arrangement.spacedBy(7.dp), Alignment.CenterVertically) {
                    CategoryFace(model, first.chatId, held, 20.dp)
                    Text(first.category, color = skin.bubbleSub, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (row.isPicture) Pictures(model, row, widest, fates, bounds, all) else Plain(model, row, widest, fates, all)
        }
        // Хвостик, как у сообщений Telegram.
        Canvas(Modifier.size(9.dp, 13.dp)) {
            if (row.isLast) drawPath(Path().apply {
                lineTo(0f, size.height)
                lineTo(size.width, size.height)
                cubicTo(size.width * 0.45f, size.height * 0.92f, size.width * 0.08f, size.height * 0.5f, 0f, 0f)
                close()
            }, bubble)
        }
    }
}

@Composable
private fun Pictures(model: AppModel, row: FeedRow.Message, widest: Dp, fates: Fates, bounds: HashMap<String, LayoutCoordinates>, all: List<Tile>) {
    val layout = remember(row.tiles, widest) { Mosaic.lay(row.tiles.map { it.ratio }, widest.value) }
    val caption = row.tiles[0].item.comment
    val (above, below) = (if (row.showsName) 3.dp else 12.5.dp) to (if (caption.isEmpty()) 12.5.dp else 3.dp)
    Box(Modifier.padding(3.dp).size(layout.width.dp, layout.height.dp).clip(RoundedCornerShape(above, above, if (row.isLast && caption.isEmpty()) 3.dp else below, below))) {
        row.tiles.forEachIndexed { i, tile ->
            val place = layout.places[i]
            // Одиночный снимок и пара в ряду достаточно крупные, чтобы показать их резче миниатюры.
            PictureTile(model, tile, fates.of(tile), Modifier.offset(place.x.dp, place.y.dp).size(place.width.dp, place.height.dp), place.width > 130, bounds, all)
        }
        if (caption.isEmpty()) Row(Modifier.align(Alignment.BottomEnd).padding(6.dp).background(Color(0x73000000), CircleShape).padding(8.dp, 2.dp), verticalAlignment = Alignment.CenterVertically) { TimeMark(row.time, fates.worst(row.tiles), Color.White) }
    }
    if (caption.isNotEmpty()) Row(Modifier.width((layout.width + 6).dp).padding(start = 11.dp, end = 9.dp, top = 2.dp, bottom = 6.dp), Arrangement.SpaceBetween, Alignment.Bottom) {
        Text(caption, Modifier.weight(1f, fill = false), color = skin.ink, fontSize = 15.5.sp, lineHeight = 20.sp)
        Row(Modifier.padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) { TimeMark(row.time, fates.worst(row.tiles), skin.bubbleSub) }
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PictureTile(model: AppModel, tile: Tile, fate: Fate, modifier: Modifier, large: Boolean, bounds: HashMap<String, LayoutCoordinates>, all: List<Tile>) = Box(
    modifier.background(skin.tile).combinedClickable(onLongClick = { model.toggle(tile) }) { model.press(tile, all) }.semantics { contentDescription = tile.item.name; selected = model.picked.containsKey(tile.key) },
    Alignment.Center,
) {
    val picture = (if (large) rememberSharp(model, tile) else null) ?: rememberThumb(model, tile)
    if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    if (isVeiled(model, tile)) Veil()
    if (tile.item.type == ItemType.VIDEO) {
        val movie = model.videos.playing[tile.key]
        Box(Modifier.fillMaxSize().onGloballyPositioned { bounds[tile.key] = it })
        if (movie != null) MiniVideo(model.videos, tile, movie)
        if (movie?.hasFrame != true) {
            if (fate == Fate.Stored) Box(Modifier.size(46.dp).background(Color(0x73000000), CircleShape), Alignment.Center) { Icon(painterResource(R.drawable.ic_play), null, Modifier.size(28.dp), Color.White) }
            if (movie == null) Text(Words.length(tile.item.seconds), Modifier.align(Alignment.TopStart).padding(6.dp).background(Color(0x73000000), CircleShape).padding(8.dp, 2.dp), color = Color.White, fontSize = 12.sp, lineHeight = 16.sp)
        }
    }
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
private fun Plain(model: AppModel, row: FeedRow.Message, widest: Dp, fates: Fates, all: List<Tile>) {
    val tile = row.tiles[0]
    val fate = fates.of(tile)
    val music by model.app.music.view.collectAsStateWithLifecycle()
    val isCurrent = music?.song?.key == tile.key
    val isPlaying = isCurrent && music?.isPlaying == true
    val chosen = model.picked.containsKey(tile.key)
    Row(
        Modifier.widthIn(min = 210.dp, max = widest).combinedClickable(onLongClick = { model.toggle(tile) }) { model.press(tile, all) }.background(if (chosen) Color(0x3340A7E3) else Color.Transparent).padding(start = 9.dp, end = 9.dp, top = 8.dp, bottom = 6.dp).semantics { selected = chosen },
    ) {
        Box(Modifier.size(46.dp).background(if (chosen) skin.accent else skin.bubbleAccent, CircleShape), Alignment.Center) {
            val icon = if (chosen) R.drawable.ic_check else if (tile.item.type != ItemType.AUDIO) tile.item.type.icon else if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
            if (fate == Fate.Stored || chosen || isCurrent) Icon(painterResource(icon), if (isPlaying) "Пауза" else null, Modifier.size(26.dp), Color.White) else Mark(fate, 46)
        }
        Column(Modifier.weight(1f, fill = false).padding(start = 11.dp)) {
            Text(tile.title, color = if (isCurrent) skin.link else skin.ink, fontSize = 15.5.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, maxLines = 3, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text((if (tile.item.seconds > 0) Words.length(tile.item.seconds) + ", " else "") + Words.size(tile.item.size), Modifier.weight(1f, fill = false).padding(end = 16.dp), color = skin.bubbleSub, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 1)
                TimeMark(row.time, fate, skin.bubbleSub)
            }
        }
    }
}
