package com.mediasafe.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.R
import com.mediasafe.app.storage.Section
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.work.ReserveView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate

val Section.icon get() = when (this) {
    Section.ALL -> R.drawable.ic_chats
    Section.PHOTOS -> R.drawable.ic_photo
    Section.VIDEOS -> R.drawable.ic_video
    Section.MUSIC -> R.drawable.ic_audio
    Section.FILES -> R.drawable.ic_file
    Section.NOTES -> R.drawable.ic_note
}

val Section.tint get() = when (this) {
    Section.ALL, Section.PHOTOS -> Tints.Sky
    Section.VIDEOS -> Tints.Red
    Section.MUSIC -> Tints.Orange
    Section.FILES -> Tints.Teal
    Section.NOTES -> Tints.Green
}

/** Сведения о группе или категории, как профиль чата в Telegram: что здесь лежит и кто это видит. */
@Composable
fun InfoScreen(model: AppModel, archives: List<Archive>, place: Screen.Info) {
    val archive = archives.firstOrNull { it.chatId == place.chatId } ?: return LaunchedEffect(Unit) { model.back() }.let { }
    val context = LocalContext.current
    val category = place.category
    val held = category?.let(archive.categories::get)
    if (category != null && category.isNotEmpty() && held?.card?.gone != false) return LaunchedEffect(Unit) { model.back() }.let { }
    val places by model.engine.places.collectAsStateWithLifecycle()
    val reserves by model.engine.reserve.views.collectAsStateWithLifecycle()
    val totals by produceState(emptyMap<Section, Int>(), archive, category) { value = withContext(Dispatchers.Default) { Places.totals(listOf(archive), category = category) } }
    val info = places[archive.chatId]

    StatusIcons(!skin.dark, !skin.dark)
    Box(Modifier.fillMaxSize().background(skin.ground)) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).windowInsetsPadding(WindowInsets.navigationBars).padding(bottom = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.windowInsetsPadding(WindowInsets.statusBars).padding(24.dp, 26.dp, 24.dp, 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (category == null) GroupFace(model, archive, 104.dp) else CategoryFace(model, archive.chatId, held, 104.dp)
                Text(if (category == null) archive.title else held?.card?.name ?: "Без категории", Modifier.padding(top = 14.dp).semantics { heading() }, color = skin.ink, fontSize = 23.sp, lineHeight = 29.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                val count = totals[Section.ALL] ?: 0
                Text(if (count > 0) Words.items(count) else if (archive.isComplete) "пока пусто" else "читаю каталог…", Modifier.padding(top = 2.dp), color = skin.sub, fontSize = 15.sp)
            }
            Row(Modifier.padding(12.dp, 0.dp, 12.dp, 6.dp), Arrangement.spacedBy(9.dp)) {
                Shortcut(R.drawable.ic_search, "Поиск") {
                    model.show(archive.chatId, category, Section.ALL)
                    model.search = ""
                }
                Shortcut(R.drawable.ic_calendar, "Календарь") {
                    model.show(archive.chatId, category, Section.ALL)
                    model.engine.options.update { it.copy(view = com.mediasafe.app.storage.ShelfView.FEED) }
                    model.ask(Dialog.Calendar(Shelves.find(archives, archive.chatId, category, ""), LocalDate.now()))
                }
                Shortcut(R.drawable.ic_open, "В Telegram") { if (!Telegram.openGroup(context, archive.chatId)) model.notice = "Приложения Telegram на этом телефоне нет." }
            }
            Card {
                val isOpen = info?.isOpen == true
                val word = if (archive.isChannel) "канал" else "группа"
                val secrecy = when {
                    category != null -> "Категория в «${archive.title}»"
                    info == null -> if (archive.isChannel) "Канал в Telegram" else "Группа в Telegram"
                    isOpen -> if (archive.isChannel) "Открытый канал!" else "Открытая группа!"
                    info.members <= 1 -> (if (archive.isChannel) "Закрытый " else "Закрытая ") + word + ", в " + (if (archive.isChannel) "нём" else "ней") + " только вы"
                    else -> (if (archive.isChannel) "Закрытый " else "Закрытая ") + word + ", " + Words.members(info.members)
                }
                val note = if (isOpen) "Содержимое зашифровано, но сами файлы видны всем" else if (category == null) "В настоящем Telegram здесь лежит только шифр" else "Название зашифровано, Telegram его не видит"
                Row(Modifier.padding(16.dp, 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tint(if (isOpen) R.drawable.ic_warning else R.drawable.ic_lock, if (isOpen) Tints.Red else Tints.Green)
                    Column(Modifier.padding(start = 18.dp)) {
                        Text(secrecy, color = if (isOpen) skin.red else skin.ink, fontSize = 16.sp, lineHeight = 21.sp)
                        Text(note, color = skin.sub, fontSize = 13.5.sp, lineHeight = 18.sp)
                    }
                }
            }
            val shown = Section.entries.filter { it != Section.ALL && (totals[it] ?: 0) > 0 }
            if (shown.isNotEmpty()) Card {
                for (section in shown) CardRow(section.icon, section.tint, section.count(totals.getValue(section))) { model.show(archive.chatId, category, section) }
            }
            Card {
                if (category == null) {
                    val view = reserves[archive.chatId] ?: ReserveView()
                    CardRow(R.drawable.ic_shield, Tints.Teal, "Страховка от удаления", insuranceState(archive.reserveId != 0L, view)) { model.ask(Dialog.Insurance) }
                    CardRow(R.drawable.ic_add, Tints.Sky, "Новая категория") { model.askForCategory(archive.chatId) }
                    CardRow(R.drawable.ic_close, Tints.Grey, "Убрать из приложения", "В Telegram ничего не удалится") { model.askToRemoveGroup(archive.chatId, archive.title) }
                } else if (held != null) {
                    CardRow(R.drawable.ic_edit, Tints.Sky, "Название и значок") { model.askToChange(archive.chatId, category) }
                    CardRow(R.drawable.ic_close, Tints.Grey, "Убрать категорию", "Сами материалы останутся") { model.askToRemoveCategory(archive.chatId, category, held.card.name) }
                } else CardRow(R.drawable.ic_add, Tints.Sky, "Новая категория") { model.askForCategory(archive.chatId) }
            }
        }
        Box(Modifier.windowInsetsPadding(WindowInsets.statusBars).padding(8.dp, 5.dp)) { RoundAction(R.drawable.ic_back, "Назад") { model.back() } }
    }
}

@Composable
private fun RowScope.Shortcut(icon: Int, text: String, onClick: () -> Unit) = Column(
    Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).background(skin.box).clickable(role = Role.Button, onClick = onClick).padding(4.dp, 11.dp), horizontalAlignment = Alignment.CenterHorizontally,
) {
    Icon(painterResource(icon), null, Modifier.size(25.dp), skin.accent)
    Text(text, Modifier.padding(top = 4.dp), color = skin.link, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
}
