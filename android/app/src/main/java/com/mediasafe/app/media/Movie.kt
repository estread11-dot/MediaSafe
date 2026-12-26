package com.mediasafe.app.media

import android.content.Context
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.mediasafe.app.crypto.SealedReader
import java.io.IOException

/**
 * Сколько расшифрованного плеер держит в памяти. Без этого предела он занимал бы под каждое видео больше ста
 * мегабайт.
 */
@OptIn(UnstableApi::class)
fun roomFor(megabytes: Int): LoadControl = DefaultLoadControl.Builder().setTargetBufferBytes(megabytes shl 20).setPrioritizeTimeOverSizeThresholds(false).build()

/** Телефон не умеет проигрывать такую запись. */
class MovieUnreadableException : IOException("Запись не проигрывается")

/**
 * Видео из архива. Плеер читает зашифрованный материал прямо из памяти, на диск открытое видео не попадает.
 *
 * @param from с какого места начать, миллисекунды.
 * @param muted без звука. Такое видео не мешает музыке, которая играет рядом.
 * @param room сколько мегабайт готовить заранее.
 */
@OptIn(UnstableApi::class)
class Movie(context: Context, private val reader: SealedReader, from: Long, muted: Boolean, play: Boolean = true, room: Int = 32) {
    /** Почему не вышло. */
    var trouble by mutableStateOf<IOException?>(null)
        private set
    var size by mutableStateOf(VideoSize.UNKNOWN)
        private set

    /** Первый кадр уже есть. До этого видна миниатюра. */
    var hasFrame by mutableStateOf(false)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var isWaiting by mutableStateOf(true)
        private set
    var length by mutableLongStateOf(0L)
        private set
    var place by mutableLongStateOf(from)
        private set
    var isMuted by mutableStateOf(muted)
        private set
    var speed by mutableFloatStateOf(1f)
        private set

    /** Запись доиграла до конца. Когда она идёт по кругу, этого не бывает. */
    var finished: () -> Unit = {}

    private val player: ExoPlayer = ExoPlayer.Builder(context).setLoadControl(roomFor(room)).build().apply {
        setHandleAudioBecomingNoisy(true)
        addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                trouble = reader.failure ?: MovieUnreadableException()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                size = videoSize
            }

            override fun onRenderedFirstFrame() {
                hasFrame = true
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) finished()
            }

            override fun onEvents(player: Player, events: Player.Events) = look()
        })
        setMediaSource(ProgressiveMediaSource.Factory(SealedData.Shared(reader)).createMediaSource(MediaItem.fromUri("safe://item")))
        if (from > 0) seekTo(from)
        playWhenReady = play
    }

    init {
        hear(!muted)
        player.prepare()
    }

    /** Играть по кругу. */
    var isLooping: Boolean
        get() = player.repeatMode == Player.REPEAT_MODE_ONE
        set(loop) {
            player.repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        }

    /** Освежает то, что видно на экране. */
    fun look() {
        isPlaying = player.isPlaying || player.playWhenReady && player.playbackState == Player.STATE_BUFFERING
        isWaiting = player.playbackState == Player.STATE_BUFFERING
        length = player.duration.takeIf { it != C.TIME_UNSET } ?: 0
        place = player.currentPosition
    }

    fun showOn(view: TextureView) = player.setVideoTextureView(view)

    fun toggle() {
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        if (player.isPlaying) player.pause() else player.play()
    }

    fun pause() = player.pause()

    fun seekTo(millis: Long) {
        player.seekTo(millis)
        look()
    }

    fun mute(mute: Boolean) {
        if (mute != isMuted) hear(!mute)
    }

    /** Беззвучному видео не нужны ни звуковая дорожка, ни право на динамик: музыка из-за него не замолчит. */
    private fun hear(sound: Boolean) {
        isMuted = !sound
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !sound).build()
        player.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), sound)
    }

    fun turnSpeed() {
        speed = SPEEDS[(SPEEDS.indexOf(speed) + 1) % SPEEDS.size]
        player.setPlaybackSpeed(speed)
    }

    fun close() {
        finished = {}
        // Плеер может ждать данных из сети: сначала будим его, потом прощаемся.
        reader.close()
        player.release()
    }

    private companion object {
        val SPEEDS = listOf(1f, 1.25f, 1.5f, 2f, 0.5f)
    }
}
