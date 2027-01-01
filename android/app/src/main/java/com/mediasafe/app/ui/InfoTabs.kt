package com.mediasafe.app.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.R
import com.mediasafe.app.vault.ItemType

/** Сколько плиток в ряду галереи на этом экране. */
@Composable
fun columnsOfWindow(): Int {
    val size = LocalWindowInfo.current.containerSize
    return with(LocalDensity.current) { Feed.columns(size.width.toDp().value, size.height.toDp().value) }
}

/** Углы верхнего ряда плиток скруглены, как в профиле Telegram. */
fun cornerOf(index: Int, count: Int, columns: Int) = RoundedCornerShape(topStart = if (index == 0) 14.dp else 0.dp, topEnd = if (index == minOf(count, columns) - 1) 14.dp else 0.dp)

/** Плитка «Медиа». У видео внизу слева треугольник и длина. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MediaTile(model: AppModel, tile: Tile, fate: Fate, shape: Shape, onClick: () -> Unit) {
    val chosen = model.picked.containsKey(tile.key)
    Box(
        Modifier.aspectRatio(1f).clip(shape).background(skin.tile).combinedClickable(onLongClick = { model.toggle(tile) }, onClick = onClick).semantics { contentDescription = tile.item.name; selected = chosen }, Alignment.Center,
    ) {
        val picture = rememberThumb(model, tile)
        if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        if (tile.item.thumb > 0 && isVeiled(model, tile)) Veil()
        if (tile.item.thumb == 0) Column(Modifier.padding(6.dp), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
            Box(Modifier.size(40.dp).background(skin.accent, CircleShape), Alignment.Center) { Icon(painterResource(tile.item.icon), null, Modifier.size(21.dp), Color.White) }
            Text(tile.caption, color = skin.ink, fontSize = 12.sp, lineHeight = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        }
        if (tile.item.type == ItemType.VIDEO && tile.item.seconds > 0) Row(
            Modifier.align(Alignment.BottomStart).padding(5.dp).background(Color(0x73000000), RoundedCornerShape(6.dp)).padding(start = 4.dp, end = 7.dp, top = 1.dp, bottom = 1.dp), Arrangement.spacedBy(3.dp), Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_play), null, Modifier.size(14.dp), Color.White)
            Text(Words.length(tile.item.seconds), color = Color.White, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium)
        }
        TrustMark(model, tile, Modifier.align(Alignment.TopStart).padding(5.dp))
        Mark(fate)
        if (chosen) Box(Modifier.fillMaxSize().background(Color(0x4040A7E3)).border(3.dp, skin.accent)) {
            Box(Modifier.align(Alignment.TopEnd).padding(6.dp).size(22.dp).background(skin.accent, CircleShape).border(1.5.dp, Color.White, CircleShape), Alignment.Center) { Icon(painterResource(R.drawable.ic_check), null, Modifier.size(14.dp), Color.White) }
        }
    }
}

/** Видео лежит в приложении открытым или скачивается: замочек и сколько уже готово. */
@Composable
fun TrustMark(model: AppModel, tile: Tile, modifier: Modifier) {
    val trusted by model.engine.trusted.state.collectAsStateWithLifecycle()
    val video = trusted[tile.item.id] ?: return
    val view by model.engine.trusted.view.collectAsStateWithLifecycle()
    Row(modifier.background(Color(0x73000000), RoundedCornerShape(9.dp)).padding(5.dp, 2.dp), Arrangement.spacedBy(3.dp), Alignment.CenterVertically) {
        Icon(painterResource(if (video.ready) R.drawable.ic_lock_open else R.drawable.ic_save), if (video.ready) "Лежит открытым" else "Скачивается", Modifier.size(14.dp), Color.White)
        if (!video.ready) Text(if (view.id == video.id && view.fraction > 0) "${(view.fraction * 100).toInt()} %" else "в очереди", color = Color.White, fontSize = 12.sp, lineHeight = 16.sp)
    }
}

/** Строка внутри одной общей карточки: у первой скруглён верх, у последней низ, между ними тонкая черта. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Line(first: Boolean, last: Boolean, chosen: Boolean, label: String, onLongClick: () -> Unit, onClick: () -> Unit, face: @Composable () -> Unit, words: @Composable () -> Unit) = Column(
    Modifier.padding(horizontal = 12.dp).fillMaxWidth().clip(RoundedCornerShape(if (first) 18.dp else 0.dp, if (first) 18.dp else 0.dp, if (last) 18.dp else 0.dp, if (last) 18.dp else 0.dp)).background(skin.box),
) {
    Row(
        Modifier.fillMaxWidth().background(if (chosen) skin.over else Color.Transparent).combinedClickable(onLongClick = onLongClick, onClick = onClick).heightIn(min = 60.dp).padding(13.dp, 7.dp)
            .semantics { selected = chosen; contentDescription = label },
        Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
    ) {
        face()
        Column(Modifier.weight(1f)) { words() }
    }
    if (!last) HorizontalDivider(Modifier.padding(start = 72.dp), 0.7.dp, skin.line)
}

/** Файл, песня или сообщение. */
@Composable
fun FileLine(model: AppModel, tile: Tile, fate: Fate, first: Boolean, last: Boolean, onClick: () -> Unit) {
    val music by model.app.music.view.collectAsStateWithLifecycle()
    val isCurrent = music?.song?.key == tile.key
    val isPlaying = isCurrent && music?.isPlaying == true
    val chosen = model.picked.containsKey(tile.key)
    Line(first, last, chosen, tile.title, { model.toggle(tile) }, onClick, {
        Box(Modifier.size(45.dp).background(skin.accent, CircleShape), Alignment.Center) {
            val icon = if (chosen) R.drawable.ic_check else if (tile.item.type != ItemType.AUDIO) tile.item.icon else if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
            if (fate == Fate.Stored || chosen || isCurrent) Icon(painterResource(icon), if (isPlaying) "Пауза" else null, Modifier.size(24.dp), Color.White) else Mark(fate, 45)
        }
    }) {
        val note = tile.item.isNote
        Text(
            tile.title, color = if (isCurrent) skin.link else skin.ink, fontSize = 15.5.sp, lineHeight = 20.sp, fontWeight = if (note) FontWeight.Normal else FontWeight.Medium,
            maxLines = if (note) 3 else 2, overflow = TextOverflow.Ellipsis,
        )
        val facts = listOfNotNull(Words.length(tile.item.seconds).takeIf { tile.item.seconds > 0 }, Words.size(tile.item.size).takeIf { !note }, Words.date(tile.item.created))
        Text(facts.joinToString(" • "), color = skin.sub, fontSize = 13.5.sp, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Ссылка: сайт, что рядом написано и сам адрес. Долгое нажатие открывает меню. */
@Composable
fun LinkLine(model: AppModel, row: LinkRow, first: Boolean, last: Boolean) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val host = row.address.host
    val open = { if (!openSite(context, row.address.url)) model.notice = "Открыть ссылку нечем: на телефоне нет браузера." }
    Box {
        Line(first, last, false, row.address.url, { menu = true }, open, {
            Box(Modifier.size(45.dp).background(circleOf(host), RoundedCornerShape(12.dp)), Alignment.Center) { Text(initialOf(host), color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold) }
        }) {
            Text(host, color = skin.ink, fontSize = 15.5.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (row.around.isNotEmpty()) Text(row.around, color = skin.ink, fontSize = 13.5.sp, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(row.address.url, color = skin.link, fontSize = 13.5.sp, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(menu, { menu = false }) {
            @Composable
            fun line(icon: Int, text: String, work: () -> Unit) = DropdownMenuItem({ Text(text) }, { menu = false; work() }, leadingIcon = { Icon(painterResource(icon), null, Modifier.size(22.dp), skin.sub) })
            line(R.drawable.ic_open, "Открыть") { open() }
            line(R.drawable.ic_copy, "Скопировать ссылку") { model.copy(row.address.url, "Ссылка скопирована.") }
            line(R.drawable.ic_feed, "Показать в ленте") { model.showInFeed(row.tile) }
        }
    }
}
