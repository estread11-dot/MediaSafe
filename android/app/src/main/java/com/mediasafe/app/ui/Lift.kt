package com.mediasafe.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.roundToInt

/** Строка на экране: какая по счёту и где лежит. */
class Line(val index: Int, val offset: Int, val size: Int)

/**
 * Где сейчас прокрутка.
 *
 * @param from сколько строк осталось позади, вместе с видимой частью первой.
 * @param span сколько строк помещается на экран.
 */
class Seen(val from: Float, val span: Float, private val total: Int, private val usual: Float) {
    /** От нуля в начале до единицы в самом конце. */
    val place: Float get() = (from / (total - span)).coerceIn(0f, 1f)

    /** Какая часть всего видна. */
    val share: Float get() = span / total

    /** Строка и её скрытая часть в пикселях, если поставить прокрутку на это место. */
    fun at(place: Float): Pair<Int, Int> {
        val wanted = place * (total - span)
        val index = wanted.toInt().coerceIn(0, total - 1)
        return index to ((wanted - index) * usual).roundToInt()
    }

    companion object {
        /** @param end где кончается место для строк. Null, если всё помещается и листать нечего. */
        fun of(lines: List<Line>, total: Int, end: Int): Seen? {
            val inside = lines.filter { it.size > 0 && it.offset + it.size > 0 && it.offset < end }
            val (first, last) = (inside.firstOrNull() ?: return null) to inside.last()
            val from = first.index + (-first.offset).coerceAtLeast(0).toFloat() / first.size
            val to = last.index + (end - last.offset).coerceAtMost(last.size).toFloat() / last.size
            // Доли пикселя листать незачем.
            return Seen(from, to - from, total, inside.map { it.size }.average().toFloat()).takeIf { total - it.span > 0.02f }
        }
    }
}

/** Ползунок прокрутки ленты. Она перевёрнута: первая строка внизу. [hold] узнаёт, когда за ползунок взялись и когда отпустили. */
@Composable
fun BoxScope.Lift(state: LazyListState, insets: PaddingValues, hold: (Boolean) -> Unit = {}) {
    val seen by remember(state) { derivedStateOf { state.layoutInfo.run { Seen.of(visibleItemsInfo.map { Line(it.index, it.offset, it.size) }, totalItemsCount, viewportEndOffset - afterContentPadding) } } }
    Lift(seen, reversed = true, insets, hold) { place -> seen?.at(place)?.let { (index, offset) -> state.scrollToItem(index, offset) } }
}

/** Ползунок галереи и списка. [smooth] — в ряду одна строка. Плитки листаются целыми рядами, иначе они дрожали бы под пальцем. */
@Composable
fun BoxScope.Lift(state: LazyGridState, insets: PaddingValues, smooth: Boolean) {
    val seen by remember(state) { derivedStateOf { state.layoutInfo.run { Seen.of(visibleItemsInfo.map { Line(it.index, it.offset.y, it.size.height) }, totalItemsCount, viewportEndOffset - afterContentPadding) } } }
    Lift(seen, reversed = false, insets) { place -> seen?.at(place)?.let { (index, offset) -> state.scrollToItem(index, if (smooth) offset else 0) } }
}

/**
 * Ползунок у правого края. Он виден всегда, когда есть что листать: по нему понятно, где вы, а потянув за него, можно
 * быстро уйти далеко.
 */
@Composable
private fun BoxScope.Lift(seen: Seen?, reversed: Boolean, insets: PaddingValues, hold: (Boolean) -> Unit = {}, goTo: suspend (Float) -> Unit) {
    val now = seen ?: return
    val density = LocalDensity.current
    var track by remember { mutableIntStateOf(0) }
    var held by remember { mutableStateOf(false) }
    // Пока палец держит ползунок, он стоит под пальцем, а не там, где получилось бы по строкам разной высоты.
    var finger by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(held) { if (held) snapshotFlow { finger }.collectLatest { goTo(if (reversed) 1 - it else it) } }
    val size = with(density) { (now.share * track).coerceIn(minOf(56.dp.toPx(), track / 2f), track * 0.6f) }
    val way = (track - size).coerceAtLeast(1f)
    val place = if (held) finger else if (reversed) 1 - now.place else now.place
    val drag = rememberDraggableState { by -> finger = (finger + by / way).coerceIn(0f, 1f) }
    Box(Modifier.align(Alignment.TopEnd).padding(insets).padding(vertical = 6.dp).fillMaxHeight().width(24.dp).onSizeChanged { track = it.height }) {
        if (track > 0) Box(
            Modifier.offset { IntOffset(0, (way * place).roundToInt()) }.height(with(density) { size.toDp() }).width(24.dp)
                .draggable(drag, Orientation.Vertical, startDragImmediately = true, onDragStarted = { finger = place; held = true; hold(true) }, onDragStopped = { held = false; hold(false) })
                .semantics { contentDescription = "Ползунок прокрутки" },
            Alignment.CenterEnd,
        ) { Box(Modifier.padding(end = 3.dp).width(if (held) 9.dp else 5.dp).fillMaxHeight().background(skin.lift.copy(alpha = if (held) 1f else 0.8f), CircleShape)) }
    }
}
