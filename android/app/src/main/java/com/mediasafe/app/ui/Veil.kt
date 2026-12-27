package com.mediasafe.app.ui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.vault.ItemType
import kotlin.random.Random

/** Картинку видео спрятали от посторонних глаз. */
@Composable
fun isVeiled(model: AppModel, tile: Tile): Boolean {
    if (tile.item.type != ItemType.VIDEO) return false
    val options by model.engine.options.state.collectAsStateWithLifecycle()
    return options.hideVideos
}

/** Точки разбросаны как попало, но всегда одинаково: заглушки не мерцают. Каждый список ярче предыдущего. */
private val Dust = Random(7).let { random -> List(4) { List(75) { Offset(random.nextFloat(), random.nextFloat()) } } }

/** Заглушка на месте спрятанной картинки: голубой туман, как у скрытых снимков в Telegram. */
@Composable
fun Veil() {
    val colors = if (skin.dark) listOf(Color(0xFF3A5F78), Color(0xFF24404F)) else listOf(Color(0xFFA8D5F1), Color(0xFF6BB2E1))
    Spacer(Modifier.fillMaxSize().clipToBounds().drawWithCache {
        val side = 160.dp.toPx()
        val places = (0..(size.width / side).toInt()).flatMap { x -> (0..(size.height / side).toInt()).map { y -> Offset(x.toFloat(), y.toFloat()) } }
        val layers = Dust.map { dots -> places.flatMap { place -> dots.map { (place + it) * side } } }
        val fill = Brush.linearGradient(colors, Offset.Zero, Offset(size.width / 2, size.height))
        onDrawBehind {
            drawRect(fill)
            layers.forEachIndexed { i, dots -> drawPoints(dots, PointMode.Points, Color.White.copy(alpha = 0.2f + 0.18f * i), (1.1f + 0.3f * i).dp.toPx(), StrokeCap.Round) }
        }
    })
}
