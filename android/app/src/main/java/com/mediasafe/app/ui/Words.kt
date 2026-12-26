package com.mediasafe.app.ui

import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.floor

/** Числа, размеры и время по-русски. */
object Words {
    private val russian = Locale.forLanguageTag("ru-RU")
    private fun pattern(text: String): DateTimeFormatter = DateTimeFormatter.ofPattern(text, russian)
    private val typed = pattern("dd.MM.yyyy HH:mm")
    private val spokenDay = pattern("dd.MM.yyyy dd.MM.yy d MMMM yyyy")

    /** Правильное окончание: 1 файл, 2 файла, 5 файлов. */
    fun form(number: Int, one: String, few: String, many: String): String {
        val tail = number % 100
        return when {
            tail in 11..14 -> many
            tail % 10 == 1 -> one
            tail % 10 in 2..4 -> few
            else -> many
        }
    }

    private fun count(number: Int, one: String, few: String, many: String) = "$number ${form(number, one, few, many)}"
    fun files(number: Int) = count(number, "файл", "файла", "файлов")
    fun items(number: Int) = count(number, "материал", "материала", "материалов")
    fun members(number: Int) = count(number, "участник", "участника", "участников")
    fun minutes(number: Int) = count(number, "минуту", "минуты", "минут")

    fun size(bytes: Long): String {
        if (bytes < 1024) return "$bytes Б"
        val units = listOf("КБ", "МБ", "ГБ", "ТБ")
        var value = bytes / 1024.0
        var unit = 0
        while (value >= 1000 && unit < units.size - 1) {
            value /= 1024
            unit++
        }
        val text = if (value >= 100 || unit == 0) "%.0f".format(russian, value) else "%.1f".format(russian, value).removeSuffix(",0")
        return "$text ${units[unit]}"
    }

    private fun OffsetDateTime.here(): LocalDateTime = atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime()

    fun moment(time: OffsetDateTime, today: LocalDate = LocalDate.now()): String {
        val here = time.here()
        val clock = here.format(pattern("HH:mm"))
        return when {
            here.toLocalDate() == today -> "сегодня, $clock"
            here.toLocalDate() == today.minusDays(1) -> "вчера, $clock"
            else -> here.format(pattern(if (here.year == today.year) "d MMMM, HH:mm" else "d MMMM yyyy, HH:mm"))
        }
    }

    /** Заголовок над плитками: «Декабрь», а для прошлых лет ещё и год. */
    fun month(time: OffsetDateTime, today: LocalDate = LocalDate.now()): String {
        val here = time.here()
        val name = here.month.getDisplayName(TextStyle.FULL_STANDALONE, russian).replaceFirstChar { it.uppercase(russian) }
        return if (here.year == today.year) name else "$name ${here.year}"
    }

    fun date(time: OffsetDateTime): String = time.here().format(pattern("dd.MM.yyyy"))

    /** Дата в поле ввода. */
    fun typed(time: OffsetDateTime): String = time.here().format(typed)

    /** Понимает «26.12.2026», «26.12.2026 15:30» и то же самое с двумя цифрами года. */
    fun parseDate(text: String): OffsetDateTime? {
        val match = Regex("""\s*(\d{1,2})\.(\d{1,2})\.(\d{4}|\d{2})(?:[\s,]+(\d{1,2})[:.](\d{2}))?\s*""").matchEntire(text) ?: return null
        val (day, month, year, hour, minute) = match.destructured
        return try {
            LocalDateTime.of(year.toInt().let { if (it < 100) 2000 + it else it }, month.toInt(), day.toInt(), hour.toIntOrNull() ?: 0, minute.toIntOrNull() ?: 0)
                .takeIf { it.year in 1826..2200 }?.atZone(ZoneId.systemDefault())?.toOffsetDateTime()
        } catch (_: DateTimeException) {
            null
        }
    }

    /** Длительность: «0:15», «1:02:03». */
    fun length(seconds: Double): String {
        val whole = floor(seconds.coerceAtLeast(0.0)).toInt()
        val tail = "%02d".format(whole % 60)
        return if (whole >= 3600) "${whole / 3600}:%02d:$tail".format(whole / 60 % 60) else "${whole / 60}:$tail"
    }

    /** Всё, чем человек мог бы назвать дату в поиске: «26.12.2026», «26 декабря 2026», «декабрь». */
    fun spoken(time: OffsetDateTime, today: LocalDate): String {
        val here = time.here()
        val near = when (ChronoUnit.DAYS.between(here.toLocalDate(), today)) {
            0L -> " сегодня"
            1L -> " вчера"
            else -> ""
        }
        return here.format(spokenDay) + " " + here.month.getDisplayName(TextStyle.FULL_STANDALONE, russian) + near
    }

    /** Буквы для поиска: строчные, а «ё» такая же, как «е». */
    fun plain(text: String) = text.lowercase(russian).replace('ё', 'е')

    /** Через сколько Telegram сотрёт сообщение. */
    fun after(seconds: Int) = when (val days = seconds / 86_400) {
        0 -> "через несколько часов"
        1 -> "через день"
        7 -> "через неделю"
        30, 31 -> "через месяц"
        365, 366 -> "через год"
        else -> "через " + count(days, "день", "дня", "дней")
    }

    fun wait(seconds: Double) = when {
        seconds <= 60 -> "минуту"
        seconds < 3600 -> "${kotlin.math.ceil(seconds / 60).toInt()} мин"
        else -> "${kotlin.math.ceil(seconds / 3600).toInt()} ч"
    }
}
