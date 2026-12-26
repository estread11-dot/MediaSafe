package com.mediasafe.app.ui

import android.content.Context
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.mediasafe.app.R
import com.mediasafe.app.crypto.SealBrokenException
import com.mediasafe.app.crypto.SealedReader
import com.mediasafe.app.crypto.SourceException
import com.mediasafe.app.media.Photos
import com.mediasafe.app.media.SealedData
import com.mediasafe.app.telegram.TdError
import com.mediasafe.app.vault.ItemType
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

/**
 * Просмотр поверх всего. Расшифрованное живёт только в памяти: снимок целиком, а видео и звук кусками, по мере
 * того как их просит плеер. Закрыли просмотр — и расшифрованного больше нет.
 */
@Composable
fun ViewerScreen(model: AppModel, viewing: Viewing) {
    val context = LocalContext.current
    val pager = rememberPagerState(viewing.start.coerceIn(viewing.tiles.indices)) { viewing.tiles.size }
    var controls by remember { mutableStateOf(true) }
    // Название и комментарий можно поправить прямо отсюда.
    val archives by model.engine.catalog.state.collectAsStateWithLifecycle()
    fun fresh(tile: Tile) = archives?.firstOrNull { it.chatId == tile.chatId }?.items?.get(tile.item.id)?.let { tile.copy(held = it) } ?: tile
    val tile = fresh(viewing.tiles[pager.settledPage.coerceIn(viewing.tiles.indices)])
    var zoomed by remember { mutableStateOf(false) }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(tile.item.mime)) { uri -> uri?.let { SavePlace(context).file(model, tile.item, tile.chatId, it) } }

    BackHandler { model.viewing = null }
    StatusIcons(false, false)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize(), key = { viewing.tiles.getOrNull(it)?.key ?: it }, userScrollEnabled = !zoomed, beyondViewportPageCount = 0) { page ->
            val shown = fresh(viewing.tiles.getOrNull(page) ?: return@HorizontalPager)
            if (shown.item.type == ItemType.PHOTO) PhotoPage(model, shown, page == pager.settledPage, { zoomed = it }) { controls = !controls }
            else MediaPage(model, shown, page == pager.settledPage, controls) { controls = !controls }
        }
        AnimatedVisibility(controls, Modifier.align(Alignment.TopCenter), fadeIn(), fadeOut()) {
            Row(Modifier.fillMaxWidth().background(Color(0x99000000)).windowInsetsPadding(WindowInsets.safeDrawing).padding(4.dp, 2.dp), verticalAlignment = Alignment.CenterVertically) {
                IconAction(R.drawable.ic_back, "Закрыть просмотр", Color.White) { model.viewing = null }
                Column(Modifier.weight(1f).padding(horizontal = 6.dp)) {
                    Text(tile.item.name, color = Color.White, fontSize = 15.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text((if (viewing.tiles.size > 1) "${pager.settledPage + 1}/${viewing.tiles.size} · " else "") + Words.moment(tile.item.created), color = Color(0xB3FFFFFF), fontSize = 13.sp, maxLines = 1)
                }
                IconAction(R.drawable.ic_edit, "Сведения и правка", Color.White) { model.ask(Dialog.Edit(tile)) }
                IconAction(R.drawable.ic_save, "Сохранить обычную копию", Color.White) {
                    model.app.goingAway()
                    saver.launch(tile.item.name)
                }
                IconAction(R.drawable.ic_delete, "Удалить из Telegram", Color.White) { model.askToDelete(listOf(tile)) }
            }
        }
    }
}

private sealed interface Opened {
    data object Loading : Opened
    class Photo(val picture: ImageBitmap) : Opened

    /** [damaged] — содержимому нельзя верить, и миниатюра на его месте только сбивала бы с толку. */
    class Failed(val text: String, val damaged: Boolean) : Opened
}

private fun explain(error: Exception, missing: Boolean) = if (missing) "Этого файла пока нет в Telegram. Возможно, другое устройство ещё не закончило отправку." else Messages.of(error)

@Composable
private fun PhotoPage(model: AppModel, tile: Tile, current: Boolean, onZoom: (Boolean) -> Unit, onTap: () -> Unit) {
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
            Opened.Failed(explain(e, (e as? SourceException)?.cause.let { it is TdError && it.code == 404 }), e is SealBrokenException)
        }
    }
    val preview by produceState(model.thumbNow(tile.held.file), tile.key) { if (value == null) value = model.thumb(tile.chatId, tile.held.file) }
    val shown = (state as? Opened.Photo)?.picture ?: preview.takeIf { (state as? Opened.Failed)?.damaged != true }
    var scale by remember { mutableFloatStateOf(1f) }
    var shift by remember { mutableStateOf(Offset.Zero) }
    var place by remember { mutableStateOf(IntSize.Zero) }
    LaunchedEffect(current) {
        if (!current) {
            scale = 1f
            shift = Offset.Zero
        }
    }
    LaunchedEffect(scale > 1.01f, current) { if (current) onZoom(scale > 1.01f) }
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
                }) { onTap() }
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
        if (tile.item.comment.isNotEmpty() && scale <= 1.01f) Comment(tile.item.comment, Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp))
    }
}

@Composable
private fun Comment(text: String, modifier: Modifier) = Text(
    text, modifier.widthIn(max = 520.dp).background(Color(0x99000000), RoundedCornerShape(12.dp)).padding(14.dp, 9.dp), color = Color.White, fontSize = 15.sp, lineHeight = 20.sp, textAlign = TextAlign.Center, maxLines = 4, overflow = TextOverflow.Ellipsis,
)

@Composable
private fun Trouble(text: String) = Column(Modifier.widthIn(max = 420.dp).padding(28.dp).background(Color(0xD9202327), RoundedCornerShape(14.dp)).padding(24.dp, 20.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
    Icon(painterResource(R.drawable.ic_warning), null, Modifier.size(38.dp), Color(0xFFFFB86B))
    Text(text, color = Color.White, fontSize = 15.5.sp, lineHeight = 21.sp, textAlign = TextAlign.Center)
}

/** Плеер, который читает зашифрованный материал прямо из памяти. */
@OptIn(UnstableApi::class)
private class Playing(context: Context, val reader: SealedReader, from: Long) {
    var failed by mutableStateOf<String?>(null)
    var video by mutableStateOf(VideoSize.UNKNOWN)
    var playing by mutableStateOf(false)
    var waiting by mutableStateOf(true)
    var length by mutableStateOf(0L)
    var place by mutableStateOf(0L)

    val player: ExoPlayer = ExoPlayer.Builder(context).build().apply {
        setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        setHandleAudioBecomingNoisy(true)
        addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                failed = when (val reason = reader.failure) {
                    is SealBrokenException -> Messages.of(reason)
                    is SourceException -> explain(reason, (reason.cause as? TdError)?.code == 404)
                    else -> "Телефон не умеет проигрывать такую запись. Лучше всего подходят MP4 с видео H.264 и MP3. Можно сохранить обычную копию и открыть её в другой программе."
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                video = videoSize
            }

            override fun onEvents(player: Player, events: Player.Events) = look()
        })
        setMediaSource(ProgressiveMediaSource.Factory(SealedData.Factory(reader)).createMediaSource(MediaItem.Builder().setUri("safe://item").setMimeType(null).build()))
        if (from > 0) seekTo(from)
        prepare()
        playWhenReady = from == 0L
    }

    fun look() {
        playing = player.isPlaying || player.playWhenReady && player.playbackState == Player.STATE_BUFFERING
        waiting = player.playbackState == Player.STATE_BUFFERING
        length = player.duration.takeIf { it != C.TIME_UNSET } ?: 0
        place = player.currentPosition
    }

    fun toggle() {
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        if (player.isPlaying) player.pause() else player.play()
    }

    fun close() {
        // Плеер может ждать данных из сети: сначала будим его, потом прощаемся.
        reader.close()
        player.release()
    }
}

@Composable
private fun MediaPage(model: AppModel, tile: Tile, current: Boolean, controls: Boolean, onTap: () -> Unit) {
    val context = LocalContext.current
    var now by remember { mutableStateOf<Playing?>(null) }
    var trouble by remember { mutableStateOf("") }
    val view = LocalView.current
    var from by remember { mutableLongStateOf(0L) }
    // Плеер живёт, только пока страница на экране, а приложение открыто.
    LifecycleStartEffect(tile.key, current) {
        if (current) try {
            now = Playing(context, model.engine.originals.open(tile.chatId, tile.item), from)
        } catch (e: IOException) {
            trouble = Messages.of(e)
        }
        onStopOrDispose {
            // Кто вернулся в приложение, продолжит с того же места, а кто пролистал, начнёт сначала.
            from = if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) 0 else now?.player?.currentPosition ?: 0
            now?.close()
            now = null
        }
    }
    val playing = now
    LaunchedEffect(playing) {
        while (playing != null) {
            playing.look()
            delay(200)
        }
    }
    DisposableEffect(playing?.playing) {
        view.keepScreenOn = playing?.playing == true && tile.item.type == ItemType.VIDEO
        onDispose { view.keepScreenOn = false }
    }
    val preview by produceState(model.thumbNow(tile.held.file), tile.key) { if (value == null) value = model.thumb(tile.chatId, tile.held.file) }
    Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { onTap() } }, Alignment.Center) {
        val size = playing?.video ?: VideoSize.UNKNOWN
        if (tile.item.type == ItemType.VIDEO) {
            if (playing != null && playing.failed == null) {
                val ratio = if (size.width > 0 && size.height > 0) size.width * size.pixelWidthHeightRatio / size.height else if (tile.item.width > 0) tile.item.width.toFloat() / tile.item.height else 16 / 9f
                AndroidView({ TextureView(it) }, Modifier.fitting(ratio).semantics { contentDescription = "Видео ${tile.item.name}" }, update = { playing.player.setVideoTextureView(it) })
            }
            if (size == VideoSize.UNKNOWN) preview?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
        } else Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(22.dp)) {
            Box(Modifier.size(160.dp).background(circleOf(4L), CircleShape), Alignment.Center) { Icon(painterResource(R.drawable.ic_audio), null, Modifier.size(72.dp), Color.White) }
            Text(tile.item.name, Modifier.padding(horizontal = 32.dp), color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
        }
        val problem = playing?.failed ?: trouble.ifEmpty { null }
        if (problem != null) Trouble(problem) else if (playing?.waiting != false && current) Box(Modifier.size(56.dp).background(Color(0x99000000), CircleShape), Alignment.Center) { Ring(null, 44.dp) }
        AnimatedVisibility(controls && playing != null && problem == null, Modifier.align(Alignment.BottomCenter), fadeIn(), fadeOut()) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (tile.item.comment.isNotEmpty()) Comment(tile.item.comment, Modifier.padding(16.dp, 0.dp, 16.dp, 12.dp))
                if (playing != null) PlayerControls(playing)
            }
        }
    }
}

/** Самый большой прямоугольник с таким отношением сторон, который помещается на экране. */
private fun Modifier.fitting(ratio: Float) = layout { measurable, room ->
    val width = minOf(room.maxWidth, (room.maxHeight * ratio).toInt())
    val place = measurable.measure(Constraints.fixed(width, minOf(room.maxHeight, (width / ratio).toInt())))
    layout(place.width, place.height) { place.place(0, 0) }
}

@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlayerControls(playing: Playing) {
    var dragged by remember { mutableStateOf<Float?>(null) }
    Row(Modifier.fillMaxWidth().background(Color(0x99000000)).windowInsetsPadding(WindowInsets.safeDrawing).heightIn(min = 58.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        IconAction(if (playing.playing) R.drawable.ic_pause else R.drawable.ic_play, if (playing.playing) "Пауза" else "Играть", Color.White, onClick = playing::toggle)
        val length = playing.length.coerceAtLeast(1)
        // Пока ползунок тащат, не перематываем на каждое движение: каждая перемотка требует новых данных.
        Slider(
            dragged ?: (playing.place.toFloat() / length).coerceIn(0f, 1f), { dragged = it }, Modifier.weight(1f).padding(horizontal = 6.dp).semantics { contentDescription = "Перемотка" },
            onValueChangeFinished = {
                dragged?.let { playing.player.seekTo((it * length).toLong()) }
                playing.look()
                dragged = null
            },
            thumb = { Box(Modifier.size(16.dp).background(skin.accent, CircleShape)) },
            track = { state ->
                // Тонкая линия, как в Telegram.
                Box(Modifier.fillMaxWidth().height(3.dp).background(Color(0x59FFFFFF), CircleShape)) { Box(Modifier.fillMaxWidth(state.value).height(3.dp).background(skin.accent, CircleShape)) }
            },
        )
        Text(Words.length((dragged?.times(length)?.toDouble() ?: playing.place.toDouble()) / 1000) + " / " + Words.length(playing.length / 1000.0), Modifier.padding(horizontal = 8.dp), color = Color.White, fontSize = 13.sp)
    }
}
