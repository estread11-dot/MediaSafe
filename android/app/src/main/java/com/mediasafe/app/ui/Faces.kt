package com.mediasafe.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import com.mediasafe.app.R
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.CategoryCard
import com.mediasafe.app.vault.Held

private val plainCircle = Brush.verticalGradient(listOf(Color(0xFFB6C0C8), Color(0xFF97A3AD)))

/** Первая буква названия: её видно, пока нет картинки. */
fun initialOf(title: String) = title.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "#"

/** Некоторые знаки, например «✏», без этой пометки рисуются не цветной картинкой, а простой чёрной буквой. */
fun colorful(emoji: String) = if (emoji.isEmpty() || emoji.endsWith('\uFE0F')) emoji else emoji + '\uFE0F'

/** Кружок с картинкой, эмодзи или буквой. */
@Composable
fun Face(sign: String, fill: Brush, side: Dp, picture: ImageBitmap? = null) = Box(Modifier.size(side).clip(CircleShape).background(fill), Alignment.Center) {
    if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    else Text(sign, color = Color.White, fontSize = (side.value * 0.42f).sp, lineHeight = (side.value * 0.5f).sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 1, softWrap = false)
}

/** Логотип группы, тот же, что стоит у неё в Telegram. */
@Composable
fun GroupFace(model: AppModel, archive: Archive, side: Dp) {
    val picture by produceState(model.thumbNow(model.faceKeyOf(archive)), archive.chatId, archive.faceKey) { value = model.face(archive) }
    Face(initialOf(archive.title), circleOf(archive.chatId), side, picture)
}

/** Значок категории. Null — у материалов без категории. */
@Composable
fun CategoryFace(model: AppModel, chatId: Long, held: Held<CategoryCard>?, side: Dp) {
    if (held == null) return Box(Modifier.size(side).background(plainCircle, CircleShape), Alignment.Center) { Icon(painterResource(R.drawable.ic_folder), null, Modifier.size(side * 0.46f), Color.White) }
    val picture by produceState(if (held.card.thumb > 0) model.thumbNow(held.file) else null, held.file) { value = if (held.card.thumb > 0) model.thumb(chatId, held.file) else null }
    Face(colorful(held.card.icon).ifEmpty { initialOf(held.card.name) }, circleOf(held.card.id), side, picture)
}
