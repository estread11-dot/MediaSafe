package com.mediasafe.app.ui

import android.net.ConnectivityManager
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import com.mediasafe.app.R
import com.mediasafe.app.crypto.SourceException
import com.mediasafe.app.media.Movie
import com.mediasafe.app.storage.FeedVideo
import com.mediasafe.app.vault.ItemType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Решает, какие видео сейчас играют в ленте: те, что хорошо видны и не слишком тяжёлые. Прокрутили мимо —
 * видео закрывается, и расшифрованного от него в памяти не остаётся.
 */
class FeedVideos(private val model: AppModel) {
    /** Что играет: маленькое, по кругу и сначала без звука. */
    val playing = mutableStateMapOf<String, Movie>()
    private val refused = HashSet<String>()
    private val places = HashMap<String, Long>()

    /**
     * @param visible видео на экране, самые заметные первыми.
     * @param hold новые пока не заводить, а то, что уже играет, не прерывать.
     */
    suspend fun show(visible: List<Tile>, hold: Boolean = false) {
        val wanted = visible.filter { it.item.type == ItemType.VIDEO && it.key !in refused }.take(AT_ONCE + 2).filter { it.key in playing || !hold && fits(it) }.take(AT_ONCE)
        val keys = wanted.map { it.key }.toSet()
        playing.keys.filter { it !in keys }.forEach(::close)
        for (tile in wanted) if (tile.key !in playing) try {
            playing[tile.key] = Movie(model.app, model.engine.play(tile.chatId, tile.item), places[tile.key] ?: 0, muted = true, room = 6).apply { isLooping = true }
        } catch (_: IOException) {
            // Архив заперли в ту же секунду.
        }
    }

    private suspend fun fits(tile: Tile): Boolean {
        val mode = model.engine.options.state.value.feedVideo
        if (mode == FeedVideo.PICTURE) return false
        if (model.engine.trusted.state.value[tile.item.id]?.ready == true || withContext(Dispatchers.IO) { model.engine.originals.isHere(tile.item) }) return true
        // Тяжёлые видео ради картинки в ленте не скачиваются.
        if (tile.item.size > LARGEST || model.engine.catalog.find(tile.chatId)?.hasOriginal(tile.item) != true) return false
        return mode == FeedVideo.ALWAYS || !model.app.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered
    }

    fun stop() = playing.keys.toList().forEach(::close)

    /** Где остановилось видео в ленте: просмотр продолжит с этого места. */
    fun placeOf(tile: Tile): Long = playing[tile.key]?.place ?: places[tile.key] ?: 0

    /** Просмотр закрыли. В ленте видео пойдёт дальше оттуда же. */
    fun remember(tile: Tile, place: Long) {
        places[tile.key] = place
    }

    /** Звук включается только у одного видео. Музыка, если она играла, на это время замолкает. */
    fun toggleSound(key: String) {
        val movie = playing[key] ?: return
        val sound = movie.isMuted
        model.app.music.hold(sound)
        playing.forEach { (other, known) -> known.mute(other != key || !sound) }
    }

    /** Видео не играет. Миниатюра с кнопкой остаётся, а причину объяснит просмотр. */
    fun refuse(key: String, trouble: IOException) {
        // Пропала связь — это ненадолго. А если дело в самой записи, пробовать снова незачем.
        if (trouble !is SourceException) refused += key
        close(key)
    }

    private fun close(key: String) {
        val movie = playing.remove(key) ?: return
        if (movie.length > 0) places[key] = movie.place
        if (!movie.isMuted) model.app.music.hold(false)
        movie.close()
    }

    /** Архив заперли. */
    fun forget() {
        stop()
        refused.clear()
        places.clear()
    }

    private companion object {
        const val LARGEST = 50L shl 20

        /** Больше одновременно играть не должно: телефону это тяжело. */
        const val AT_ONCE = 2
    }
}

/**
 * Видео внутри сообщения: закрывает собой миниатюру, а сверху показывает, сколько осталось, и звук.
 *
 * @param whole показать целиком. Иначе лишнее по краям обрезается.
 */
@OptIn(UnstableApi::class)
@Composable
fun BoxScope.MiniVideo(videos: FeedVideos, tile: Tile, movie: Movie, whole: Boolean = false) {
    LaunchedEffect(movie) {
        while (true) {
            movie.look()
            movie.trouble?.let { return@LaunchedEffect videos.refuse(tile.key, it) }
            delay(250)
        }
    }
    Box(Modifier.fillMaxSize().clipToBounds(), Alignment.Center) {
        val ratio = movie.size.run { if (width > 0 && height > 0) width * pixelWidthHeightRatio / height else tile.ratio }
        // Пока первого кадра нет, видна миниатюра под ним.
        AndroidView({ TextureView(it) }, (if (whole) Modifier.fitting(ratio) else Modifier.covering(ratio)).alpha(if (movie.hasFrame) 1f else 0f), update = movie::showOn)
    }
    Row(
        Modifier.align(Alignment.TopStart).padding(6.dp).clip(CircleShape).background(Color(0x73000000)).clickable(role = Role.Button) { videos.toggleSound(tile.key) }.padding(9.dp, 4.dp),
        Arrangement.spacedBy(6.dp), Alignment.CenterVertically,
    ) {
        Text(Words.length((if (movie.length > 0) movie.length - movie.place else (tile.item.seconds * 1000).toLong()) / 1000.0), color = Color.White, fontSize = 12.sp, lineHeight = 16.sp)
        Icon(painterResource(if (movie.isMuted) R.drawable.ic_mute else R.drawable.ic_volume), if (movie.isMuted) "Включить звук" else "Выключить звук", Modifier.size(15.dp), Color.White)
    }
}

/** Заполняет всё место, а лишнее по краям обрезается поровну. */
private fun Modifier.covering(ratio: Float) = layout { measurable, room ->
    val width = maxOf(room.maxWidth, (room.maxHeight * ratio).toInt())
    val place = measurable.measure(Constraints.fixed(width, maxOf(room.maxHeight, (width / ratio).toInt())))
    layout(room.maxWidth, room.maxHeight) { place.place((room.maxWidth - place.width) / 2, (room.maxHeight - place.height) / 2) }
}

/** Самый большой прямоугольник с таким отношением сторон, который помещается на экране. */
fun Modifier.fitting(ratio: Float) = layout { measurable, room ->
    val width = minOf(room.maxWidth, (room.maxHeight * ratio).toInt())
    val place = measurable.measure(Constraints.fixed(width, minOf(room.maxHeight, (width / ratio).toInt())))
    layout(place.width, place.height) { place.place(0, 0) }
}
