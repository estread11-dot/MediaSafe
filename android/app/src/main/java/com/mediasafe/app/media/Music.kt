package com.mediasafe.app.media

import android.app.PendingIntent
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.mediasafe.app.App
import com.mediasafe.app.MainActivity
import com.mediasafe.app.R
import com.mediasafe.app.storage.Repeat
import com.mediasafe.app.vault.ItemCard
import com.mediasafe.app.work.Originals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException

data class Song(val chatId: Long, val item: ItemCard) {
    val key get() = "$chatId/${item.id}"
}

/** Что сейчас играет. */
data class MusicView(val songs: List<Song>, val at: Int, val isPlaying: Boolean, val repeat: Repeat) {
    val song get() = songs[at]
}

/**
 * Музыка. Играет и тогда, когда приложение свернули, погасили экран или архив заперся сам: песни открываются
 * по отдельному пропуску. Система показывает кнопки на запертом экране, но названий и обложек не знает.
 *
 * Все вызовы идут из главного потока.
 */
@OptIn(UnstableApi::class)
class Music(private val app: App) {
    private class Playing(val songs: List<Song>, val pass: Originals.Pass, val player: ExoPlayer, val session: MediaSession)

    private var now: Playing? = null
    private var stopping: Job? = null
    private var held = false

    /** Сколько песен подряд не открылось. */
    private var failures = 0
    private val scope = CoroutineScope(Dispatchers.Main)
    private val _view = MutableStateFlow<MusicView?>(null)
    val view: StateFlow<MusicView?> = _view.asStateFlow()

    /** Песня не открылась. */
    var trouble: (Song, IOException) -> Unit = { _, _ -> }

    val session: MediaSession? get() = now?.session
    val place: Long get() = now?.player?.currentPosition ?: 0
    val length: Long get() = now?.player?.duration?.takeIf { it != C.TIME_UNSET } ?: 0

    /**
     * Играет песни подряд, начиная с этой.
     * @throws IOException архив заперт.
     */
    fun play(songs: List<Song>, start: Int) {
        val pass = app.engine.originals.pass(songs.map { it.chatId to it.item })
        stop()
        failures = 0
        val player = ExoPlayer.Builder(app).setLoadControl(roomFor(4)).build().apply {
            setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            // Вынули наушники — музыка замолкает.
            setHandleAudioBecomingNoisy(true)
            // Экран погас, а процессор и сеть ещё нужны.
            setWakeMode(C.WAKE_MODE_NETWORK)
            setMediaSources(songs.mapIndexed { i, song -> source(song, i, songs.size, pass) }, start, 0)
            repeatMode = modeOf(app.engine.options.state.value.musicRepeat)
        }
        val open = PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        now = Playing(songs, pass, player, MediaSession.Builder(app, player).setSessionActivity(open).build())
        player.addListener(Watcher(player))
        app.startService(Intent(app, MusicService::class.java))
        player.prepare()
        player.play()
        forgetLater()
        show()
    }

    /** Ключ не должен лежать в памяти, если про музыку забыли: выключили её или она так и не заиграла. */
    private fun forgetLater() {
        stopping?.cancel()
        stopping = scope.launch {
            delay(FORGET_AFTER)
            stop()
        }
    }

    private fun source(song: Song, number: Int, total: Int, pass: Originals.Pass): MediaSource {
        val about = MediaMetadata.Builder().setTitle("МедиаСейф").setArtist("Песня ${number + 1} из $total").build()
        return ProgressiveMediaSource.Factory(SealedData.Own { pass.open(song.chatId, song.item) }, Nameless)
            .createMediaSource(MediaItem.Builder().setMediaId("${number + 1}").setUri("safe://song").setMediaMetadata(about).build())
    }

    private inner class Watcher(private val player: ExoPlayer) : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = show()

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_READY) failures = 0
            // Доиграла последняя.
            if (state == Player.STATE_ENDED) stop()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) = if (isPlaying) stopping?.cancel().let { } else forgetLater()

        override fun onPlayerError(error: PlaybackException) {
            val playing = now ?: return
            val song = playing.songs[player.currentMediaItemIndex]
            trouble(song, generateSequence(error.cause) { it.cause }.filterIsInstance<IOException>().firstOrNull { it is com.mediasafe.app.crypto.SourceException || it is com.mediasafe.app.crypto.SealBrokenException } ?: MovieUnreadableException())
            // Одна испорченная песня не должна остановить остальные.
            if (++failures < playing.songs.size && player.hasNextMediaItem()) {
                player.seekToNextMediaItem()
                player.prepare()
            } else {
                stop()
            }
        }
    }

    private fun show() {
        val playing = now
        _view.value = playing?.let { MusicView(it.songs, it.player.currentMediaItemIndex, it.player.isPlaying || it.player.playWhenReady && it.player.playbackState == Player.STATE_BUFFERING, app.engine.options.state.value.musicRepeat) }
    }

    fun toggle() = now?.player?.run { if (playWhenReady) pause() else play() }
    fun next() = now?.player?.run { if (hasNextMediaItem()) seekToNextMediaItem() else seekTo(0, 0) }

    /** В первые секунды это прошлая песня, а потом начало этой. */
    fun previous() = now?.player?.seekToPrevious()
    fun seekTo(millis: Long) = now?.player?.seekTo(millis)
    fun jump(at: Int) = now?.player?.run {
        seekTo(at, 0)
        play()
    }

    /** Выключен, одна песня по кругу, все подряд. */
    fun turnRepeat() {
        val next = Repeat.entries[(app.engine.options.state.value.musicRepeat.ordinal + 1) % Repeat.entries.size]
        app.engine.options.update { it.copy(musicRepeat = next) }
        now?.player?.repeatMode = modeOf(next)
        show()
    }

    private fun modeOf(repeat: Repeat) = when (repeat) {
        Repeat.OFF -> Player.REPEAT_MODE_OFF
        Repeat.ONE -> Player.REPEAT_MODE_ONE
        Repeat.ALL -> Player.REPEAT_MODE_ALL
    }

    /** Включили видео со звуком: музыка замолкает, а потом продолжается. */
    fun hold(hold: Boolean) {
        val player = now?.player ?: return
        if (hold) {
            if (player.playWhenReady) held = true
            player.pause()
        } else if (held) {
            held = false
            player.play()
        }
    }

    /** Выключает музыку и забывает ключ. */
    fun stop() {
        val playing = now ?: return
        now = null
        held = false
        stopping?.cancel()
        playing.session.release()
        playing.player.release()
        playing.pass.close()
        app.stopService(Intent(app, MusicService::class.java))
        show()
    }

    private companion object {
        const val FORGET_AFTER = 10 * 60_000L
    }
}

/** Держит музыку на плаву, пока приложения не видно, и отдаёт системе кнопки: на запертом экране и на наушниках. */
@OptIn(UnstableApi::class)
class MusicService : MediaSessionService() {
    private val music get() = (application as App).music

    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(DefaultMediaNotificationProvider.Builder(this).setChannelId("music").setChannelName(R.string.music_channel).build().apply { setSmallIcon(R.drawable.ic_audio) })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val session = music.session
        if (session != null && !isSessionAdded(session)) addSession(session)
        super.onStartCommand(intent, flags, startId)
        // Без приложения играть нечего: ключа у службы нет.
        return START_NOT_STICKY
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = music.session

    /** Приложение смахнули из списка недавних. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (music.view.value?.isPlaying != true) music.stop()
    }
}

/**
 * Не пускает дальше подписи, которые лежат внутри самой песни: название, исполнителя и обложку. Иначе система
 * показала бы их на запертом экране.
 */
@OptIn(UnstableApi::class)
private object Nameless : ExtractorsFactory {
    override fun createExtractors(): Array<Extractor> = DefaultExtractorsFactory().createExtractors().map(::Quiet).toTypedArray()

    private class Quiet(private val inner: Extractor) : Extractor {
        override fun sniff(input: ExtractorInput) = inner.sniff(input)
        override fun getSniffFailureDetails() = inner.sniffFailureDetails
        override fun getUnderlyingImplementation() = inner.underlyingImplementation
        override fun read(input: ExtractorInput, seekPosition: PositionHolder) = inner.read(input, seekPosition)
        override fun seek(position: Long, timeUs: Long) = inner.seek(position, timeUs)
        override fun release() = inner.release()
        override fun init(output: ExtractorOutput) = inner.init(object : ExtractorOutput {
            // У некоторых песен подписи идут отдельной дорожкой.
            override fun track(id: Int, type: Int): TrackOutput = if (type == C.TRACK_TYPE_METADATA) DiscardingTrackOutput() else Track(output.track(id, type))
            override fun endTracks() = output.endTracks()
            override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
        })
    }

    private class Track(private val inner: TrackOutput) : TrackOutput {
        override fun format(format: Format) = inner.format(format.buildUpon().setMetadata(null).setLabel(null).build())
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int) = inner.sampleData(input, length, allowEndOfInput, sampleDataPart)
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) = inner.sampleData(data, length, sampleDataPart)
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) = inner.sampleMetadata(timeUs, flags, size, offset, cryptoData)
    }
}
