package com.mediasafe.app.ui

import android.view.OrientationEventListener
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Constraints

// Горизонтальное видео на стоящем экране показывается лёжа и занимает его целиком: человеку остаётся повернуть само
// устройство. Если автоповорот включён, вслед за ним повернётся и экран, и видео окажется в нём уже ровно. Поворачивается
// именно содержимое, а не экран: новый Android на планшетах не слушает просьб приложения повернуть экран.

/** Почти квадратное не поворачивается: поля у него и так узкие. */
private const val LYING = 1.15f

/** Поворачивать ли запись с таким отношением ширины к высоте на экране такого размера. */
fun turnsOn(ratio: Float, width: Int, height: Int) = height > width && ratio > LYING

/** Поворачивает содержимое на четверть круга по часовой стрелке и отдаёт ему весь экран. Касания поворачиваются вместе с ним. */
fun Modifier.turned(turn: Boolean): Modifier = if (!turn) this else layout { measurable, room ->
    val place = measurable.measure(Constraints.fixed(room.maxHeight, room.maxWidth))
    layout(room.maxWidth, room.maxHeight) { place.placeWithLayer((room.maxWidth - place.width) / 2, (room.maxHeight - place.height) / 2) { rotationZ = 90f } }
}

/** Отступы от вырезов и системных полос в системе координат повёрнутого: его левый край теперь у верха экрана. */
@Composable
fun turnedInsets(turn: Boolean): WindowInsets {
    val insets = WindowInsets.safeDrawing
    if (!turn) return insets
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    return WindowInsets(insets.getTop(density), insets.getRight(density, direction), insets.getBottom(density), insets.getLeft(density, direction))
}

/**
 * Держат ли устройство боком, пока экран стоит. Так бывает, когда автоповорот выключен: тогда «влево» для человека — это
 * «вверх» для экрана. Датчик работает, только пока это нужно.
 */
@Composable
fun isHeldSideways(active: Boolean): Boolean {
    val context = LocalContext.current
    val view = LocalView.current
    var sideways by remember { mutableStateOf(false) }
    DisposableEffect(active) {
        val listener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees == ORIENTATION_UNKNOWN) return
                // Насколько устройство повернули относительно того, как сейчас нарисован экран.
                val turned = (degrees + (view.display?.rotation ?: 0) * 90) % 360
                sideways = turned in 60..120 || turned in 240..300
            }
        }
        if (active && listener.canDetectOrientation()) listener.enable()
        onDispose {
            listener.disable()
            sideways = false
        }
    }
    return active && sideways
}
