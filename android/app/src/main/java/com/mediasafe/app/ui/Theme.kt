package com.mediasafe.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mediasafe.app.storage.Theme

/** Цвета приложения. Светлая тема голубая, тёмная графитовая, без синевы. */
class Skin(
    val dark: Boolean,
    val bar: Color,
    val onBar: Color,
    val back: Color,

    /** Позади карточек: в настройках и сведениях. */
    val ground: Color,
    val box: Color,
    val ink: Color,
    val sub: Color,
    val line: Color,
    val over: Color,
    val tile: Color,
    val accent: Color,
    val link: Color,
    val red: Color,
    val green: Color,
    val warnSoft: Color,
    val warnText: Color,
    val sky: Brush,
    val skyInk: Color,

    /** Сообщение в ленте. */
    val bubble: Color,

    /** Плашка с датой. */
    val pill: Color,

    /** Ползунок прокрутки. */
    val lift: Color,
)

private val Light = Skin(
    dark = false, bar = Color.White, onBar = Color(0xFF2B2F33), back = Color.White, ground = Color(0xFFF1F3F6), box = Color.White, ink = Color(0xFF17191C), sub = Color(0xFF7D868F),
    line = Color(0xFFE4E8EB), over = Color(0xFFF1F4F6), tile = Color(0xFFE9EFF3), accent = Color(0xFF40A7E3), link = Color(0xFF168ACD), red = Color(0xFFC73A33),
    green = Color(0xFF2B9458), warnSoft = Color(0xFFFFF4DB), warnText = Color(0xFF8A5A00),
    sky = Brush.linearGradient(listOf(Color(0xFFA9D6F0), Color(0xFFBFE1F3), Color(0xFFC8E6E2))), skyInk = Color(0x73FFFFFF),
    bubble = Color.White, pill = Color(0x804F8CB0), lift = Color(0xFF66727B),
)

private val Dark = Skin(
    dark = true, bar = Color(0xFF1F2224), onBar = Color(0xFFF1F3F4), back = Color(0xFF1F2224), ground = Color(0xFF16181A), box = Color(0xFF282B2E), ink = Color(0xFFF1F3F4), sub = Color(0xFF98A1A7),
    line = Color(0xFF141618), over = Color(0xFF2B2F32), tile = Color(0xFF2A2E31), accent = Color(0xFF3D9FDB), link = Color(0xFF64BEF3), red = Color(0xFFFF8D85),
    green = Color(0xFF4CC27E), warnSoft = Color(0xFF3B3324), warnText = Color(0xFFF2CD7F),
    sky = Brush.linearGradient(listOf(Color(0xFF15181A), Color(0xFF1A1E20), Color(0xFF202427))), skyInk = Color(0x14FFFFFF),
    bubble = Color(0xFF2B2F32), pill = Color(0xB3101214), lift = Color(0xFFA9B2B8),
)

private val LocalSkin = staticCompositionLocalOf { Light }
val skin: Skin @Composable get() = LocalSkin.current

@Composable
fun AppTheme(theme: Theme, content: @Composable () -> Unit) {
    val chosen = if (theme == Theme.DARK || theme == Theme.SYSTEM && isSystemInDarkTheme()) Dark else Light
    val scheme = (if (chosen.dark) darkColorScheme() else lightColorScheme()).copy(
        primary = chosen.accent, onPrimary = Color.White, secondary = chosen.accent, background = chosen.back, onBackground = chosen.ink, surface = chosen.back,
        onSurface = chosen.ink, onSurfaceVariant = chosen.sub, surfaceContainer = chosen.box, surfaceContainerLow = chosen.box, surfaceContainerHigh = chosen.box,
        surfaceContainerHighest = chosen.over, outline = chosen.sub, outlineVariant = chosen.line, error = chosen.red, secondaryContainer = chosen.over, onSecondaryContainer = chosen.ink,
    )
    MaterialTheme(scheme, Corners, Letters) { CompositionLocalProvider(LocalSkin provides chosen, content = content) }
}

/** Углы у всплывающих меню скруглены, а буквы стоят так же плотно, как в Telegram. */
private val Corners = Shapes(extraSmall = RoundedCornerShape(16.dp))
private val Letters = Typography().run { copy(bodyLarge = bodyLarge.copy(letterSpacing = 0.sp), bodySmall = bodySmall.copy(letterSpacing = 0.sp), labelLarge = labelLarge.copy(letterSpacing = 0.sp)) }

/** Цвета кружков групп и категорий. Цвет закреплён за каждой, как в Telegram. */
private val circles = listOf(
    0xFFFF9A7A to 0xFFF4645C, 0xFFFFC56E to 0xFFF59A45, 0xFF9BDB7C to 0xFF4FBF67, 0xFF5FE0D2 to 0xFF2BB8AB, 0xFF74D3FB to 0xFF2F9FEA,
).map { (from, to) -> Brush.verticalGradient(listOf(Color(from), Color(to))) }

/** Название над сообщением того же цвета, что и кружок, только темнее: иначе его не прочитать на белом. */
private val inks = listOf(0xFFD9553B, 0xFFCC7A16, 0xFF3D9E54, 0xFF2996AD, 0xFF2A8AD0).map(::Color)

private fun shade(id: Long) = (Math.abs(id) % circles.size).toInt()
private fun shade(id: String) = id.sumOf { it.code } % circles.size

fun circleOf(id: Long): Brush = circles[shade(id)]
fun circleOf(id: String): Brush = circles[shade(id)]
fun inkOf(id: Long): Color = inks[shade(id)]
fun inkOf(id: String): Color = inks[shade(id)]

/** Квадратики под значками в настройках. */
object Tints {
    val Sky = Color(0xFF35A7EA)
    val Orange = Color(0xFFF2A12E)
    val Green = Color(0xFF4DBB5F)
    val Red = Color(0xFFEB5A55)
    val Teal = Color(0xFF2BB5A8)
    val Grey = Color(0xFF8D99A3)
}
