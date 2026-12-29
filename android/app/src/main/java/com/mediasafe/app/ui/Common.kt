package com.mediasafe.app.ui

import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.mediasafe.app.R

/** Цвет часов и значков в строке состояния: тёмные на светлом, светлые на тёмном. */
@Composable
fun StatusIcons(darkOnTop: Boolean, darkBelow: Boolean) {
    val window = LocalActivity.current?.window ?: return
    SideEffect {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = darkOnTop
            isAppearanceLightNavigationBars = darkBelow
        }
    }
}

/** Запрещает снимки экрана. Окно не видно и в списке недавних приложений. */
@Composable
fun HideFromScreenshots(hide: Boolean) {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(window, hide) {
        // Экран мог быть спрятан и без этой просьбы, тогда открывать его потом нельзя.
        val already = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        if (hide) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (hide && !already) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

/** Плавает над содержимым: светлая плашка с мягкой тенью, как в новом Telegram для Android. */
@Composable
fun Modifier.floating(shape: Shape = CircleShape, fill: Color = skin.box): Modifier {
    val shade = Color.Black.copy(alpha = if (skin.dark) 0.7f else 0.28f)
    return shadow(5.dp, shape, clip = false, ambientColor = shade, spotColor = shade).clip(shape).background(fill)
}

/** Круглая плавающая кнопка. */
@Composable
fun RoundAction(@DrawableRes icon: Int, label: String, modifier: Modifier = Modifier, side: Dp = 46.dp, tint: Color = skin.onBar, fill: Color = skin.box, onClick: () -> Unit) = Box(
    modifier.size(side).floating(fill = fill).clickable(role = Role.Button, onClick = onClick), Alignment.Center,
) { Icon(painterResource(icon), label, Modifier.size(24.dp), tint) }

/** Карточка со строками: так устроены настройки и сведения. */
@Composable
fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) = Column(
    modifier.padding(horizontal = 12.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(skin.box).padding(vertical = 5.dp), content = content,
)

/** Строка карточки: цветной квадратик со значком, название и пояснение под ним. */
@Composable
fun CardRow(@DrawableRes icon: Int, tint: Color, title: String, note: String = "", value: String = "", ink: Color = skin.ink, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 56.dp).padding(16.dp, 8.dp), verticalAlignment = Alignment.CenterVertically,
) {
    Tint(icon, tint)
    Column(Modifier.weight(1f).padding(start = 18.dp)) {
        Text(title, color = ink, fontSize = 16.sp, lineHeight = 21.sp)
        if (note.isNotEmpty()) Text(note, color = skin.sub, fontSize = 13.5.sp, lineHeight = 18.sp)
    }
    if (value.isNotEmpty()) Text(value, Modifier.padding(start = 10.dp), color = skin.link, fontSize = 15.sp)
}

@Composable
fun Tint(@DrawableRes icon: Int, tint: Color) = Box(Modifier.size(32.dp).clip(RoundedCornerShape(9.dp)).background(tint), Alignment.Center) { Icon(painterResource(icon), null, Modifier.size(19.dp), Color.White) }

/** Шапка экрана: полоса, как в Telegram. */
@Composable
fun TopBar(content: @Composable RowScope.() -> Unit) = Row(
    Modifier.fillMaxWidth().background(skin.bar).windowInsetsPadding(WindowInsets.statusBars).height(56.dp).padding(horizontal = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
    content = content,
)

@Composable
fun BarTitle(title: String, subtitle: String = "", modifier: Modifier = Modifier) = Column(modifier) {
    Text(title, Modifier.semantics { heading() }, color = skin.onBar, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    if (subtitle.isNotEmpty()) Text(subtitle, color = skin.onBar.copy(alpha = 0.8f), fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
fun IconAction(@DrawableRes icon: Int, label: String, tint: Color = skin.onBar, enabled: Boolean = true, onClick: () -> Unit) = Box(
    Modifier.size(48.dp).alpha(if (enabled) 1f else 0.4f).clip(CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = onClick),
    Alignment.Center,
) { Icon(painterResource(icon), label, Modifier.size(24.dp), tint) }

/** Кружок группы с её первой буквой. */
@Composable
fun Avatar(title: String, brush: Brush, side: Dp) = Box(Modifier.size(side).background(brush, CircleShape), Alignment.Center) {
    Text(title.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "#", color = Color.White, fontSize = (side.value * 0.42f).sp, fontWeight = FontWeight.SemiBold)
}

/** Главная кнопка: голубая, с белой надписью. */
@Composable
fun MainButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false, onClick: () -> Unit) = Row(
    modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.5f).clip(RoundedCornerShape(12.dp)).background(skin.accent)
        .clickable(enabled = enabled && !busy, role = Role.Button, onClick = onClick).heightIn(min = 50.dp).padding(horizontal = 16.dp),
    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
    verticalAlignment = Alignment.CenterVertically,
) {
    if (busy) CircularProgressIndicator(Modifier.size(20.dp), Color.White, strokeWidth = 2.5.dp)
    Text(text, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
}

@Composable
fun TextAction(text: String, modifier: Modifier = Modifier, color: Color = skin.link, enabled: Boolean = true, onClick: () -> Unit) = Box(
    modifier.alpha(if (enabled) 1f else 0.4f).clip(RoundedCornerShape(8.dp)).clickable(enabled = enabled, role = Role.Button, onClick = onClick).heightIn(min = 48.dp).padding(horizontal = 12.dp),
    Alignment.Center,
) { Text(text, color = color, fontSize = 15.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center) }

@Composable
fun Note(text: String, modifier: Modifier = Modifier, color: Color = skin.sub, align: TextAlign = TextAlign.Start) = Text(text, modifier, color = color, fontSize = 14.5.sp, lineHeight = 20.sp, textAlign = align)

@Composable
fun Warning(text: String, modifier: Modifier = Modifier) = Text(
    text, modifier.fillMaxWidth().background(skin.warnSoft, RoundedCornerShape(10.dp)).padding(14.dp, 11.dp), color = skin.warnText, fontSize = 14.5.sp, lineHeight = 20.sp,
)

@Composable
fun ErrorText(text: String) {
    if (text.isNotEmpty()) Text(text, Modifier.fillMaxWidth(), color = skin.red, fontSize = 14.5.sp, lineHeight = 20.sp)
}

/** Поле ввода. Подпись остаётся видна, когда поле заполнено. */
@Composable
fun Field(
    value: String, label: String, modifier: Modifier = Modifier, hint: String = "", lines: Int = 1, type: KeyboardType = KeyboardType.Text, enabled: Boolean = true,
    onDone: (() -> Unit)? = null, onChange: (String) -> Unit,
) = OutlinedTextField(
    value, onChange, modifier.fillMaxWidth(), enabled = enabled, label = { Text(label) }, placeholder = if (hint.isEmpty()) null else ({ Text(hint, color = skin.sub.copy(alpha = 0.7f)) }),
    singleLine = lines == 1, maxLines = lines, shape = RoundedCornerShape(12.dp),
    keyboardOptions = KeyboardOptions(keyboardType = type, imeAction = if (onDone != null) ImeAction.Done else if (lines == 1) ImeAction.Next else ImeAction.Default),
    keyboardActions = if (onDone == null) KeyboardActions.Default else KeyboardActions(onDone = { onDone() }),
)

/** Пароль. Глаз рядом показывает набранное: на телефоне легко промахнуться. */
@Composable
fun SecretField(value: String, label: String, modifier: Modifier = Modifier, enabled: Boolean = true, onDone: (() -> Unit)? = null, onChange: (String) -> Unit) {
    var shown by remember { mutableStateOf(false) }
    OutlinedTextField(
        value, onChange, modifier.fillMaxWidth(), enabled = enabled, label = { Text(label) }, singleLine = true, shape = RoundedCornerShape(12.dp),
        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = { IconAction(R.drawable.ic_eye, if (shown) "Скрыть пароль" else "Показать пароль", if (shown) skin.link else skin.sub) { shown = !shown } },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = if (onDone != null) ImeAction.Done else ImeAction.Next),
        keyboardActions = if (onDone == null) KeyboardActions.Default else KeyboardActions(onDone = { onDone() }),
    )
}

/** Небо с рисунками: собственный фон приложения. */
@Composable
fun Sky() {
    val doodles = painterResource(R.drawable.doodles)
    val ink = skin.skyInk
    Canvas(Modifier.fillMaxSize().background(skin.sky)) {
        val side = 300.dp.toPx()
        var y = 0f
        while (y < size.height) {
            var x = 0f
            while (x < size.width) {
                translate(x, y) { with(doodles) { draw(androidx.compose.ui.geometry.Size(side, side), alpha = ink.alpha, colorFilter = ColorFilter.tint(ink.copy(alpha = 1f))) } }
                x += side
            }
            y += side
        }
    }
}

/** Экраны входа и замка: небо и карточка посередине. */
@Composable
fun Backdrop(content: @Composable ColumnScope.() -> Unit) {
    StatusIcons(!skin.dark, !skin.dark)
    Box(Modifier.fillMaxSize()) {
        Sky()
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                Modifier.widthIn(max = 460.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(skin.back).padding(24.dp, 26.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                content = content,
            )
        }
    }
}

/** Ползунок тонкой линией, как в Telegram. Значение от нуля до единицы. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThinSlider(value: Float, label: String, modifier: Modifier = Modifier, ink: Color = skin.sub, onChange: (Float) -> Unit, onDone: () -> Unit) = Slider(
    value, onChange, modifier.semantics { contentDescription = label }, onValueChangeFinished = onDone,
    thumb = { Box(Modifier.size(16.dp).background(skin.accent, CircleShape)) },
    track = { state -> Box(Modifier.fillMaxWidth().height(3.dp).background(ink.copy(alpha = 0.3f), CircleShape)) { Box(Modifier.fillMaxWidth(state.value).height(3.dp).background(skin.accent, CircleShape)) } },
)

@Composable
fun Logo(side: Dp) = Image(painterResource(R.drawable.logo), null, Modifier.size(side))

/** Дуга хода отправки. Пока доля неизвестна, просто крутится. */
@Composable
fun Ring(fraction: Float?, side: Dp, color: Color = Color.White) = if (fraction == null || fraction <= 0f) {
    CircularProgressIndicator(Modifier.size(side), color, strokeWidth = 2.5.dp)
} else {
    CircularProgressIndicator({ fraction }, Modifier.size(side).semantics { contentDescription = "Отправлено ${(fraction * 100).toInt()} процентов" }, color, strokeWidth = 2.5.dp, trackColor = Color.Transparent)
}
