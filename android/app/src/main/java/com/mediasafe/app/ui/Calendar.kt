package com.mediasafe.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mediasafe.app.R
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/** Куда перейти в ленте. */
sealed interface Leap {
    data class ToDay(val day: LocalDate) : Leap
    data class ToItem(val key: String) : Leap
}

/** Место в ленте: какое сообщение было самым нижним и насколько оно уехало под край. */
class Anchor(val place: Any, val key: String, val offset: Int)

/** Ответ на набранный день: сам этот день или почему его нет и какие есть рядом. */
sealed interface DaySearch {
    data class Go(val day: LocalDate) : DaySearch

    /** @param near ближайший день, где что-то есть. */
    data class Missing(val text: String, val near: LocalDate?) : DaySearch
}

object Calendars {
    fun find(typed: String, days: Set<LocalDate>, today: LocalDate): DaySearch {
        val day = Words.parseDay(typed, today)?.day ?: return DaySearch.Missing("Не понимаю эту дату. Напишите, например: 2 января 2027 или 2.01.2027.", null)
        if (day in days) return DaySearch.Go(day)
        val near = listOfNotNull(days.filter { it < day }.maxOrNull(), days.filter { it > day }.minOrNull())
        if (near.isEmpty()) return DaySearch.Missing("Здесь пока ничего нет.", null)
        return DaySearch.Missing("${Words.day(day, today)} ничего не добавляли. Рядом: ${near.joinToString(" и ") { Words.day(it, today) }}.", near.minBy { abs(ChronoUnit.DAYS.between(it, day)) })
    }

    /** Клетки по неделям, с понедельника. До первого числа и после последнего пусто. */
    fun cells(month: YearMonth): List<List<LocalDate?>> = (List(month.atDay(1).dayOfWeek.value - 1) { null } + (1..month.lengthOfMonth()).map(month::atDay)).chunked(7).map { week -> week + List(7 - week.size) { null } }
}

/** Календарь: дни, когда что-то добавляли, выделены. Нажатие открывает ленту на этом дне. */
@Composable
fun CalendarBox(model: AppModel, tiles: List<Tile>, start: LocalDate, close: () -> Unit) {
    val today = LocalDate.now()
    val options by model.engine.options.state.collectAsStateWithLifecycle()
    val content = remember(tiles, options.hideVideos) { Feed.days(tiles, options.hideVideos) }
    val first = YearMonth.from(content.keys.minOrNull() ?: today)
    val last = YearMonth.from(maxOf(content.keys.maxOrNull() ?: today, today))
    var month by remember { mutableStateOf(YearMonth.from(start)) }
    var chosen by remember { mutableStateOf(start) }
    var typed by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    fun go(day: LocalDate) {
        close()
        model.leap = Leap.ToDay(day)
    }
    val find = {
        if (typed.isNotBlank()) when (val answer = Calendars.find(typed, content.keys, today)) {
            is DaySearch.Go -> go(answer.day)
            is DaySearch.Missing -> {
                error = answer.text
                answer.near?.let { near ->
                    chosen = near
                    month = YearMonth.from(near)
                }
            }
        }
    }
    DialogBox("Календарь", close, {
        TextAction("Закрыть", onClick = close)
        if (typed.isNotBlank()) TextAction("Перейти", onClick = find)
    }) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconAction(R.drawable.ic_back, "Месяц назад", skin.sub, month > first) { month = month.minusMonths(1) }
            Text(Words.monthAndYear(month), Modifier.weight(1f), color = skin.ink, fontSize = 17.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
            IconAction(R.drawable.ic_forward, "Месяц вперёд", skin.sub, month < last) { month = month.plusMonths(1) }
        }
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row { for (name in listOf("пн", "вт", "ср", "чт", "пт", "сб", "вс")) Text(name, Modifier.weight(1f), color = skin.sub, fontSize = 12.5.sp, textAlign = TextAlign.Center) }
            for (week in Calendars.cells(month)) Row { for (day in week) Cell(model, day, content[day], day == today, day == chosen, Modifier.weight(1f)) { go(it) } }
        }
        Field(typed, "Или наберите день", hint = "2 января 2027", onDone = find) {
            typed = it.take(30)
            error = ""
        }
        ErrorText(error)
    }
}

@Composable
private fun Cell(model: AppModel, day: LocalDate?, content: DayContent?, isToday: Boolean, isChosen: Boolean, modifier: Modifier, go: (LocalDate) -> Unit) {
    Box(modifier.aspectRatio(1f).padding(1.5.dp), Alignment.Center) {
        if (day == null) return@Box
        val press = if (content == null) Modifier else Modifier.clickable(role = Role.Button) { go(day) }.semantics { contentDescription = "${Words.day(day)}: ${Words.items(content.count)}" }
        val ring = if (isChosen) Modifier.border(2.dp, skin.accent, CircleShape) else if (isToday) Modifier.border(1.dp, skin.sub, CircleShape) else Modifier
        Box(Modifier.fillMaxSize().then(ring).clip(CircleShape).background(if (content != null) skin.accent else Color.Transparent).then(press), Alignment.Center) {
            val picture = content?.picture?.let { rememberThumb(model, it) }
            if (picture != null) {
                Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                Box(Modifier.fillMaxSize().background(Color(0x59000000)))
            }
            Text("${day.dayOfMonth}", color = if (content != null) Color.White else skin.ink, fontSize = 15.sp, fontWeight = if (content != null) FontWeight.SemiBold else FontWeight.Normal)
        }
    }
}
