package com.mediasafe.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.R
import com.mediasafe.app.media.Music
import com.mediasafe.app.media.MusicView
import com.mediasafe.app.media.Song
import kotlinx.coroutines.delay

private val Song.title get() = Tile(chatId, com.mediasafe.app.vault.Held(item, ""), "").title

/** Где сейчас песня и сколько она длится, миллисекунды. */
@Composable
private fun placeOf(music: Music, view: MusicView): Pair<Long, Long> {
    val place by produceState(music.place to music.length, view) {
        while (true) {
            value = music.place to music.length.let { if (it > 0) it else (view.song.item.seconds * 1000).toLong() }
            delay(300)
        }
    }
    return place
}

/** Полоска под шапкой, пока играет музыка. Нажатие открывает плеер целиком. */
@Composable
fun MusicStrip(model: AppModel, modifier: Modifier = Modifier) {
    val music = model.app.music
    val view = music.view.collectAsStateWithLifecycle().value ?: return
    val (place, length) = placeOf(music, view)
    Column(modifier.fillMaxWidth().floating(RoundedCornerShape(16.dp)).clickable(role = Role.Button) { model.ask(Dialog.Player) }) {
        Row(Modifier.heightIn(min = 46.dp).padding(start = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconAction(if (view.isPlaying) R.drawable.ic_pause else R.drawable.ic_play, if (view.isPlaying) "Пауза" else "Играть", skin.accent) { music.toggle() }
            Column(Modifier.weight(1f)) {
                Text(view.song.title, color = skin.ink, fontSize = 14.5.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${Words.length(place / 1000.0)} из ${Words.length(length / 1000.0)}", color = skin.sub, fontSize = 12.5.sp, lineHeight = 16.sp)
            }
            RepeatAction(view.repeat, "песня", skin.sub) { music.turnRepeat() }
            IconAction(R.drawable.ic_next, "Следующая песня", skin.sub, view.songs.size > 1) { music.next() }
            IconAction(R.drawable.ic_close, "Выключить музыку", skin.sub) { music.stop() }
        }
        Box(Modifier.fillMaxWidth().height(2.dp).background(skin.line)) { Box(Modifier.fillMaxWidth(if (length > 0) (place.toFloat() / length).coerceIn(0f, 1f) else 0f).height(2.dp).background(skin.accent)) }
    }
}

/** Плеер целиком: перемотка и список песен. */
@Composable
fun MusicBox(model: AppModel, close: () -> Unit) {
    val music = model.app.music
    val view = music.view.collectAsStateWithLifecycle().value ?: return close()
    val (place, length) = placeOf(music, view)
    DialogBox("Музыка", close) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(92.dp).background(circleOf(view.song.item.id), CircleShape), Alignment.Center) { Icon(painterResource(R.drawable.ic_audio), null, Modifier.size(42.dp), Color.White) }
            Text(view.song.title, Modifier.padding(top = 12.dp), color = skin.ink, fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Rewind(place, length, skin.sub, Modifier) { music.seekTo(it) }
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
            RepeatAction(view.repeat, "песня", skin.sub) { music.turnRepeat() }
            IconAction(R.drawable.ic_previous, "Предыдущая песня", skin.ink) { music.previous() }
            Box(Modifier.size(58.dp).clip(CircleShape).background(skin.accent).clickable(role = Role.Button) { music.toggle() }, Alignment.Center) { Icon(painterResource(if (view.isPlaying) R.drawable.ic_pause else R.drawable.ic_play), if (view.isPlaying) "Пауза" else "Играть", Modifier.size(32.dp), Color.White) }
            IconAction(R.drawable.ic_next, "Следующая песня", skin.ink) { music.next() }
            IconAction(R.drawable.ic_close, "Выключить музыку", skin.sub) {
                close()
                music.stop()
            }
        }
        if (view.songs.size > 1) Column {
            view.songs.forEachIndexed { i, song ->
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { music.jump(i) }.heightIn(min = 44.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    Text("${i + 1}", Modifier.widthOfNumber(), color = skin.sub, fontSize = 13.5.sp)
                    Text(song.title, Modifier.weight(1f), color = if (i == view.at) skin.link else skin.ink, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(Words.length(song.item.seconds), color = skin.sub, fontSize = 13.sp)
                }
            }
        }
        Note("Музыка играет и с выключенным экраном. На запертом телефоне видны только кнопки, без названий.")
    }
}

private fun Modifier.widthOfNumber() = this.then(Modifier.size(22.dp, 20.dp))
