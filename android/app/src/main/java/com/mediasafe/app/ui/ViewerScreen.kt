package com.mediasafe.app.ui

import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import com.mediasafe.app.R
import com.mediasafe.app.crypto.SealBrokenException
import com.mediasafe.app.crypto.SourceException
import com.mediasafe.app.media.Movie
import com.mediasafe.app.media.Photos
import com.mediasafe.app.storage.Repeat
import com.mediasafe.app.telegram.TdError
import com.mediasafe.app.vault.ItemType
import java.io.IOException
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Есть ли что-нибудь до этого материала и после него. */
private class Around(val before: Boolean, val after: Boolean)

/** То, чем просмотр управляет, пока на экране видео или снимок. */
private class Stage(val isZoomed: (Boolean) -> Unit, val isTurned: (Boolean) -> Unit, val turnControls: () -> Unit, val close: () -> Unit, val go: (Int) -> Unit, val nextVideo: () -> Unit) {
    /** Видео на экране ждёт данных из сети. */
    @Volatile
    var isHungry = false
}

/**
 * Просмотр поверх всего. Расшифрованное живёт только в памяти: снимок целиком, а видео кусками, по мере того
 * как их просит плеер. Закрыли просмотр — и расшифрованного больше нет.
 */
@Composable
fun ViewerScreen(model: AppModel, viewing: Viewing) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pager = rememberPagerState(viewing.start.coerceIn(viewing.tiles.indices)) { viewing.tiles.size }
    var controls by remember { mutableStateOf(true) }
    // Название и комментарий можно поправить прямо отсюда.
    val archives by model.engine.catalog.state.collectAsStateWithLifecycle()
    fun fresh(tile: Tile) = archives?.firstOrNull { it.chatId == tile.chatId }?.items?.get(tile.item.id)?.let { tile.copy(held = it) } ?: tile
    val tile = fresh(viewing.tiles[pager.settledPage.coerceIn(viewing.tiles.indices)])
    var zoomed by remember { mutableStateOf(false) }
    // Видео на экране лежит боком: вместе с ним поворачивается и верхняя строка.
    val screen = LocalWindowInfo.current.containerSize
    val turns = model.engine.options.state.collectAsStateWithLifecycle().value.turnVideos
    var turned by remember { mutableStateOf(turns && viewing.tiles[pager.settledPage].let { it.item.type == ItemType.VIDEO && it.item.width > 0 && turnsOn(it.ratio, screen.width, screen.height) }) }
    val sideways = isHeldSideways(turned)
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(tile.item.mime)) { uri -> uri?.let { SavePlace(context).file(model, tile.item, tile.chatId, it) } }
    val stage = remember(viewing) {
        fun go(page: Int) {
            if (page in viewing.tiles.indices) scope.launch { pager.animateScrollToPage(page) }
        }
        Stage(
            isZoomed = { zoomed = it }, isTurned = { turned = it }, turnControls = { controls = !controls }, close = { model.viewing = null }, go = { go(pager.settledPage + it) },
            nextVideo = {
                // После последнего снова первое.
                val total = viewing.tiles.size
                (1..total).map { (pager.settledPage + it) % total }.firstOrNull { viewing.tiles[it].item.type == ItemType.VIDEO }?.let { scope.launch { pager.scrollToPage(it) } }
            },
        )
    }

    // Готовится то, что откроют следом, с той стороны, куда листают.
    var last by remember { mutableIntStateOf(pager.settledPage) }
    var way by remember { mutableIntStateOf(1) }
    LaunchedEffect(pager.settledPage) {
        val page = pager.settledPage
        if (page != last) way = if (page > last) 1 else -1
        last = page
        val beside = viewing.tiles.getOrNull(page + way) ?: viewing.tiles.getOrNull(page - way)
        model.lookAhead(viewing.tiles.getOrNull(page) ?: return@LaunchedEffect, beside) { stage.isHungry }
    }

    // Видео здесь со звуком, поэтому музыка на это время замолкает.
    LaunchedEffect(tile.item.type) { if (tile.item.type == ItemType.VIDEO) model.app.music.hold(true) }
    DisposableEffect(Unit) { onDispose { model.app.music.hold(false) } }

    BackHandler { stage.close() }
    StatusIcons(false, false)
    // Просмотр закрывается и движением вниз или вверх, как в Telegram.
    var fall by remember { mutableFloatStateOf(0f) }
    var height by remember { mutableFloatStateOf(1f) }
    // Палец двигает сразу, а доводка одна: новое движение её обрывает, и они не спорят друг с другом.
    val drag = rememberDraggableState { by -> fall += by }
    var gliding by remember { mutableStateOf<Job?>(null) }
    suspend fun glide(to: Float) = animate(fall, to, animationSpec = tween(200)) { value, _ -> fall = value }
    // Держат боком, а экран не повернулся: движение вбок для человека — это движение вверх или вниз для экрана, и оно листает.
    suspend fun leaf(by: Int) {
        if (pager.settledPage + by !in viewing.tiles.indices) return glide(0f)
        glide(-by * height)
        pager.scrollToPage(pager.settledPage + by)
        fall = 0f
    }
    Box(
        Modifier.fillMaxSize().onSizeChanged { height = it.height.toFloat() }.background(Color.Black.copy(alpha = if (sideways) 1f else 1f - (abs(fall) / height).coerceIn(0f, 1f) * 0.8f))
            .draggable(drag, Orientation.Vertical, enabled = !zoomed, onDragStarted = { gliding?.cancel() }, onDragStopped = { speed ->
                val far = abs(fall) > height / 7 || abs(speed) > 2600 && abs(fall) > height / 30
                if (far && !sideways) stage.close() else gliding = scope.launch { if (far) leaf(if (fall < 0) 1 else -1) else glide(0f) }
            }),
    ) {
        HorizontalPager(pager, Modifier.fillMaxSize().graphicsLayer { translationY = fall }, key = { viewing.tiles.getOrNull(it)?.key ?: it }, userScrollEnabled = !zoomed, beyondViewportPageCount = 0) { page ->
            val shown = fresh(viewing.tiles.getOrNull(page) ?: return@HorizontalPager)
            val current = page == pager.settledPage
            val around = Around(page > 0, page < viewing.tiles.lastIndex)
            if (shown.item.type == ItemType.PHOTO) PhotoPage(model, shown, current, controls, around, stage)
            else MoviePage(model, shown, current, controls, around, if (page == viewing.start) viewing.from else 0, stage)
        }
        Box(Modifier.fillMaxSize().turned(turned)) { AnimatedVisibility(controls && fall == 0f, Modifier.align(Alignment.TopCenter), fadeIn(), fadeOut()) {
            Row(Modifier.fillMaxWidth().background(Color(0x99000000)).windowInsetsPadding(turnedInsets(turned)).padding(4.dp, 2.dp), verticalAlignment = Alignment.CenterVertically) {
                IconAction(R.drawable.ic_back, "Закрыть просмотр", Color.White, onClick = stage.close)
                Column(Modifier.weight(1f).padding(horizontal = 6.dp)) {
                    Text(tile.item.name, color = Color.White, fontSize = 15.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text((if (viewing.tiles.size > 1) "${pager.settledPage + 1}/${viewing.tiles.size} · " else "") + Words.moment(tile.item.created), color = Color(0xB3FFFFFF), fontSize = 13.sp, maxLines = 1)
                }
                if (model.search != null || model.screens.last() is Screen.Info) IconAction(R.drawable.ic_feed, "Показать в ленте", Color.White) { model.showInFeed(tile) }
                IconAction(R.drawable.ic_edit, "Сведения и правка", Color.White) { model.ask(Dialog.Edit(tile)) }
                IconAction(R.drawable.ic_save, "Сохранить обычную копию", Color.White) {
                    model.app.goingAway()
                    saver.launch(tile.item.name)
                }
                IconAction(R.drawable.ic_delete, "Удалить из Telegram", Color.White) { model.askToDelete(listOf(tile)) }
            }
        } }
    }
}

private sealed interface Opened {
    data object Loading : Opened
    class Photo(val picture: ImageBitmap) : Opened

    /** [damaged] — содержимому нельзя верить, и миниатюра на его месте только сбивала бы с толку. */
    class Failed(val text: String, val damaged: Boolean) : Opened
}

private fun explain(error: IOException) = if ((error as? SourceException)?.cause.let { it is TdError && it.code == 404 }) "Этого файла пока нет в Telegram. Возможно, другое устройство ещё не закончило отправку." else Messages.of(error)

/** Попал ли палец в саму картинку, а не в чёрное поле вокруг. */
private fun isInside(point: Offset, place: IntSize, ratio: Float): Boolean {
    val width = minOf(place.width.toFloat(), place.height * ratio)
    return abs(point.x - place.width / 2f) <= width / 2 && abs(point.y - place.height / 2f) <= width / ratio / 2
}

@Composable
private fun PhotoPage(model: AppModel, tile: Tile, current: Boolean, controls: Boolean, around: Around, stage: Stage) {
    val several = around.before || around.after
    val state by produceState<Opened>(Opened.Loading, tile.key) {
        value = try {
            val picture = withContext(Dispatchers.IO) {
                val reader = model.engine.originals.open(tile.chatId, tile.item)
                // Перелистнули — и чтение из сети тут же прерывается.
                val watch = coroutineContext.job.invokeOnCompletion { reader.close() }
                try {
                    val data = reader.readAll()
                    Photos.open(data).also { data.fill(0) }
                } finally {
                    reader.close()
                    watch.dispose()
                }
            }
            Opened.Photo(picture.asImageBitmap())
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Opened.Failed(explain(e), e is SealBrokenException)
        }
    }
    val preview by produceState(model.sharpNow(tile) ?: model.thumbNow(tile.held.file), tile.key) { if (value == null) value = model.thumb(tile.chatId, tile.held.file) }
    val shown = (state as? Opened.Photo)?.picture ?: preview.takeIf { (state as? Opened.Failed)?.damaged != true }
    var scale by remember { mutableFloatStateOf(1f) }
    var shift by remember { mutableStateOf(Offset.Zero) }
    var place by remember { mutableStateOf(IntSize.Zero) }
    var ratio by remember { mutableFloatStateOf(tile.ratio) }
    SideEffect { shown?.let { ratio = it.width.toFloat() / it.height } }
    LaunchedEffect(current) {
        if (!current) {
            scale = 1f
            shift = Offset.Zero
        }
    }
    LaunchedEffect(scale > 1.01f, current) { if (current) stage.isZoomed(scale > 1.01f) }
    LaunchedEffect(current) { if (current) stage.isTurned(false) }
    fun settle(next: Float, by: Offset) {
        scale = next.coerceIn(1f, 8f)
        val (x, y) = place.width * (scale - 1) / 2 to place.height * (scale - 1) / 2
        shift = Offset((shift.x + by.x).coerceIn(-x, x), (shift.y + by.y).coerceIn(-y, y))
    }
    Box(
        Modifier.fillMaxSize().onSizeChanged { place = it }
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { point ->
                    if (scale > 1.01f) settle(1f, Offset.Zero) else settle(3f, (Offset(size.width / 2f, size.height / 2f) - point) * 2f)
                }) { point -> if (scale > 1.01f || isInside(point, place, ratio)) stage.turnControls() else stage.close() }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        // Одним пальцем по неувеличенному снимку листают, это не наше дело.
                        if (event.changes.size < 2 && scale <= 1.01f) continue
                        val zoom = event.calculateZoom()
                        val center = event.calculateCentroid(useCurrent = false).takeIf { it != Offset.Unspecified } ?: Offset(size.width / 2f, size.height / 2f)
                        val fromMiddle = center - Offset(size.width / 2f, size.height / 2f) - shift
                        settle(scale * zoom, event.calculatePan() + fromMiddle * (1 - zoom))
                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                    } while (event.changes.any { it.pressed })
                }
            },
        Alignment.Center,
    ) {
        if (shown != null) Image(shown, tile.item.name, Modifier.fillMaxSize().graphicsLayer(scale, scale, translationX = shift.x, translationY = shift.y), contentScale = ContentScale.Fit)
        when (val now = state) {
            Opened.Loading -> Box(Modifier.size(56.dp).background(Color(0x99000000), CircleShape), Alignment.Center) { Ring(null, 44.dp) }
            is Opened.Failed -> Trouble(now.text)
            is Opened.Photo -> Unit
        }
        AnimatedVisibility(controls && scale <= 1.01f && (several || tile.item.comment.isNotEmpty()), Modifier.align(Alignment.BottomCenter), fadeIn(), fadeOut()) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (tile.item.comment.isNotEmpty()) Comment(tile.item.comment)
                Row(Modifier.fillMaxWidth().background(Color(0x99000000)).windowInsetsPadding(WindowInsets.safeDrawing), Arrangement.SpaceEvenly) {
                    if (several) {
                        IconAction(R.drawable.ic_back, "Предыдущее", Color.White, around.before) { stage.go(-1) }
                        IconAction(R.drawable.ic_forward, "Следующее", Color.White, around.after) { stage.go(1) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Comment(text: String) = Text(
    text, Modifier.padding(16.dp, 0.dp, 16.dp, 12.dp).widthIn(max = 520.dp).background(Color(0x99000000), RoundedCornerShape(12.dp)).padding(14.dp, 9.dp),
    color = Color.White, fontSize = 15.sp, lineHeight = 20.sp, textAlign = TextAlign.Center, maxLines = 4, overflow = TextOverflow.Ellipsis,
)

@Composable
private fun Trouble(text: String) = Column(Modifier.widthIn(max = 420.dp).padding(28.dp).background(Color(0xD9202327), RoundedCornerShape(14.dp)).padding(24.dp, 20.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
    Icon(painterResource(R.drawable.ic_warning), null, Modifier.size(38.dp), Color(0xFFFFB86B))
    Text(text, color = Color.White, fontSize = 15.5.sp, lineHeight = 21.sp, textAlign = TextAlign.Center)
}

@OptIn(UnstableApi::class)
@Composable
private fun MoviePage(model: AppModel, tile: Tile, current: Boolean, controls: Boolean, around: Around, start: Long, stage: Stage) {
    val context = LocalContext.current
    val view = LocalView.current
    val options by model.engine.options.state.collectAsStateWithLifecycle()
    var now by remember { mutableStateOf<Movie?>(null) }
    var trouble by remember { mutableStateOf("") }
    var from by remember { mutableLongStateOf(start) }
    var returned by remember { mutableStateOf(false) }
    // Плеер живёт, только пока страница на экране, а приложение открыто.
    LifecycleStartEffect(tile.key, current) {
        if (current) try {
            // Кто вернулся в приложение, сам решит, когда продолжить.
            now = Movie(context, model.engine.play(tile.chatId, tile.item), from, muted = false, play = !returned)
        } catch (e: IOException) {
            trouble = Messages.of(e)
        }
        onStopOrDispose {
            now?.let { movie ->
                movie.look()
                // Кто вернулся в приложение, продолжит с того же места, а кто пролистал, начнёт сначала.
                returned = !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                from = if (returned) movie.place else 0
                model.videos.remember(tile, movie.place)
                movie.close()
            }
            now = null
        }
    }
    val movie = now
    LaunchedEffect(movie) {
        while (movie != null) {
            movie.look()
            delay(200)
        }
    }
    SideEffect {
        // Пока видео само ждёт данных, запас на будущее уступает ему дорогу.
        if (current) stage.isHungry = movie?.isWaiting == true && movie.trouble == null
        movie?.isLooping = options.videoRepeat == Repeat.ONE
        movie?.finished = { if (options.videoRepeat == Repeat.ALL) stage.nextVideo() }
    }
    DisposableEffect(movie?.isPlaying) {
        view.keepScreenOn = movie?.isPlaying == true
        onDispose { view.keepScreenOn = false }
    }
    val preview by produceState(model.thumbNow(tile.held.file), tile.key) { if (value == null) value = model.thumb(tile.chatId, tile.held.file) }
    val size = movie?.size ?: VideoSize.UNKNOWN
    val ratio = if (size.width > 0 && size.height > 0) size.width * size.pixelWidthHeightRatio / size.height else tile.ratio
    var place by remember { mutableStateOf(IntSize.Zero) }
    val shape by androidx.compose.runtime.rememberUpdatedState(ratio)
    // Пока форма неизвестна, не поворачиваем: видео могло бы перевернуться дважды.
    val screen = LocalWindowInfo.current.containerSize
    val canTurn = (size.width > 0 || tile.item.width > 0) && turnsOn(ratio, screen.width, screen.height)
    val turn = canTurn && options.turnVideos
    LaunchedEffect(turn, current) { if (current) stage.isTurned(turn) }
    Box(Modifier.fillMaxSize().turned(turn).onSizeChanged { place = it }.pointerInput(Unit) { detectTapGestures { point -> if (isInside(point, place, shape)) stage.turnControls() else stage.close() } }, Alignment.Center) {
        if (movie != null && movie.trouble == null) AndroidView({ TextureView(it) }, Modifier.fitting(ratio).semantics { contentDescription = "Видео ${tile.item.name}" }, update = movie::showOn)
        if (movie?.hasFrame != true) preview?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
        val problem = movie?.trouble?.let(::explain) ?: trouble.ifEmpty { null }
        if (problem != null) Trouble(problem) else if (movie?.isWaiting != false && current) Box(Modifier.size(56.dp).background(Color(0x99000000), CircleShape), Alignment.Center) { Ring(null, 44.dp) }
        AnimatedVisibility(controls && movie != null, Modifier.align(Alignment.BottomCenter), fadeIn(), fadeOut()) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (tile.item.comment.isNotEmpty()) Comment(tile.item.comment)
                if (movie != null) MovieControls(model, movie, options.videoRepeat, around, problem != null, if (canTurn) turn else null, stage)
            }
        }
    }
}

@Composable
private fun MovieControls(model: AppModel, movie: Movie, repeat: Repeat, around: Around, broken: Boolean, turn: Boolean?, stage: Stage) = Column(Modifier.fillMaxWidth().background(Color(0x99000000)).windowInsetsPadding(turnedInsets(turn == true)).padding(horizontal = 6.dp)) {
    if (!broken) Row(verticalAlignment = Alignment.CenterVertically) { Rewind(movie.place, movie.length, Color.White, Modifier.weight(1f), movie::seekTo) }
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        RepeatAction(repeat, "видео", Color.White) { model.engine.options.update { it.copy(videoRepeat = Repeat.entries[(repeat.ordinal + 1) % Repeat.entries.size]) } }
        IconAction(R.drawable.ic_previous, "Предыдущее", Color.White, around.before) { stage.go(-1) }
        IconAction(if (movie.isPlaying) R.drawable.ic_pause else R.drawable.ic_play, if (movie.isPlaying) "Пауза" else "Играть", Color.White, !broken, onClick = movie::toggle)
        IconAction(R.drawable.ic_next, "Следующее", Color.White, around.after) { stage.go(1) }
        // Кнопка есть, только когда поворот что-то меняет: горизонтальное видео на стоящем экране.
        if (turn != null) IconAction(R.drawable.ic_turn, if (turn) "Не поворачивать видео" else "Повернуть на весь экран", if (turn) skin.accent else Color.White) { model.engine.options.update { it.copy(turnVideos = !it.turnVideos) } }
        Box(Modifier.size(48.dp).clip(CircleShape).clickable(onClickLabel = "Скорость", role = Role.Button, onClick = movie::turnSpeed), Alignment.Center) {
            Text(speedText(movie.speed), color = if (movie.speed == 1f) Color.White else skin.accent, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

private fun speedText(speed: Float) = "%.2f".format(speed).trimEnd('0').trimEnd(',', '.') + "×"

/** Повтор: выключен, одна запись по кругу или все подряд. */
@Composable
fun RepeatAction(repeat: Repeat, what: String, tint: Color, onClick: () -> Unit) = IconAction(
    if (repeat == Repeat.ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat,
    when (repeat) {
        Repeat.OFF -> "Повтор выключен"
        Repeat.ONE -> "По кругу одно и то же $what"
        Repeat.ALL -> "Включается следующее $what"
    },
    if (repeat == Repeat.OFF) tint else skin.accent, onClick = onClick,
)

/** Ползунок с временем. Пока его тащат, запись не перематывается на каждое движение: каждая перемотка требует новых данных. */
@Composable
fun Rewind(place: Long, whole: Long, ink: Color, modifier: Modifier, seek: (Long) -> Unit) {
    var dragged by remember { mutableStateOf<Float?>(null) }
    val length = whole.coerceAtLeast(1)
    Row(modifier.heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(Words.length((dragged?.times(length)?.toDouble() ?: place.toDouble()) / 1000), Modifier.padding(horizontal = 8.dp), color = ink, fontSize = 13.sp)
        ThinSlider(dragged ?: (place.toFloat() / length).coerceIn(0f, 1f), "Перемотка", Modifier.weight(1f).padding(horizontal = 4.dp), ink, { dragged = it }) {
            dragged?.let { seek((it * length).toLong()) }
            dragged = null
        }
        Text(Words.length(whole / 1000.0), Modifier.padding(horizontal = 8.dp), color = ink, fontSize = 13.sp)
    }
}
