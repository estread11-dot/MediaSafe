package com.mediasafe.app.ui

import com.mediasafe.app.vault.ItemType
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt

/** Строка ленты: дата или сообщение. */
sealed interface FeedRow {
    val key: String

    /** День, когда материалы добавили. */
    val day: LocalDate

    data class Day(override val day: LocalDate, val text: String) : FeedRow {
        override val key get() = "# $day"
    }

    /** Сообщение с материалом или с целым альбомом: материалы идут от старых к новым. */
    data class Message(override val day: LocalDate, val tiles: List<Tile>, val time: String) : FeedRow {
        override val key get() = tiles[0].key
        val isPicture get() = tiles[0].isVisual
        val isNote get() = tiles[0].item.isNote
    }
}

/** Что добавили в этот день. */
class DayContent(val count: Int, val picture: Tile?)

/** Фото и видео показываются картинкой, а у остального значок. */
val Tile.isVisual get() = item.thumb > 0 && (item.type == ItemType.PHOTO || item.type == ItemType.VIDEO)

/** Ширина к высоте. */
val Tile.ratio get() = if (item.width > 0 && item.height > 0) item.width.toFloat() / item.height else 4 / 3f

/** Когда материал добавили, по часам этого телефона. */
val Tile.added: LocalDateTime get() = item.addedAt.atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime()

/**
 * Лента: материалы идут сообщениями, как в чате Telegram. Старое вверху, новое внизу, между днями стоит дата.
 * День здесь тот, когда материал добавили, а не когда он снят.
 */
object Feed {
    /** Снимки, добавленные вместе, показываются альбомом, если это включено в настройках. */
    private val ALBUM_GAP = Duration.ofSeconds(60)

    /** Материал и когда его добавили: в большом архиве пересчитывать это каждый раз дорого. */
    private class Came(val tile: Tile, val at: LocalDateTime)

    /**
     * @param found материалы в любом порядке.
     * @param grouped собирать снимки, добавленные вместе, в альбомы. Иначе у каждого своё сообщение.
     */
    fun lay(found: List<Tile>, grouped: Boolean, today: LocalDate = LocalDate.now()): List<FeedRow> {
        val tiles = found.map { Came(it, it.added) }.sortedWith(compareBy<Came> { it.at }.thenBy { it.tile.item.id })
        val rows = ArrayList<FeedRow>(tiles.size + 16)
        var day: LocalDate? = null
        var at = 0
        while (at < tiles.size) {
            val first = tiles[at]
            var count = 1
            while (grouped && count < Mosaic.MOST && at + count < tiles.size && areTogether(first, tiles[at + count - 1], tiles[at + count])) count++
            val own = first.at.toLocalDate()
            if (day != own) rows += FeedRow.Day(own, Words.day(own, today))
            day = own
            rows += FeedRow.Message(own, tiles.subList(at, at + count).map { it.tile }, Words.clock(tiles[at + count - 1].at))
            at += count
        }
        return rows
    }

    private fun areTogether(first: Came, before: Came, next: Came): Boolean {
        val (a, b) = first.tile to next.tile
        return a.isVisual && b.isVisual && a.chatId == b.chatId && a.category == b.category && a.item.comment == b.item.comment &&
            Duration.between(before.at, next.at) <= ALBUM_GAP && first.at.toLocalDate() == next.at.toLocalDate()
    }

    /** В какие дни что добавляли. */
    fun days(tiles: List<Tile>, hideVideos: Boolean = false): Map<LocalDate, DayContent> = tiles.sortedBy { it.item.addedAt.toInstant() }.groupBy { it.added.toLocalDate() }
        .mapValues { (_, all) -> DayContent(all.size, all.firstOrNull { it.isVisual && !(hideVideos && it.item.type == ItemType.VIDEO) }) }

    /** Место этого дня в ленте, а если в него ничего не добавляли, ближайшего следующего. Минус один, если лента пуста. */
    fun placeOf(rows: List<FeedRow>, day: LocalDate): Int = rows.indexOfFirst { it is FeedRow.Day && it.day >= day }.takeIf { it >= 0 } ?: rows.indexOfLast { it is FeedRow.Day }

    /** С такой меньшей стороны окна начинается планшет (или раскрытый складной телефон). */
    const val TABLET = 600f

    /** Справа от сообщения остаётся место для круглой кнопки и ползунка. */
    private const val SIDE = 78f

    /** Длиннее такой строки читать неудобно, даже если место есть. */
    private const val LONGEST_LINE = 640f

    /** Сколько места у сообщения: ширина и высота снимка и ширина текста. */
    data class Room(val picture: Float, val height: Float, val text: Float)

    /**
     * На телефоне сообщение узкое, и поворот ничего не меняет: снимок не выше экрана, потому что не шире его половины.
     * На планшете снимок занимает всю ширину, пока помещается на экране целиком.
     *
     * @param width ширина ленты.
     * @param height высота окна.
     * @param bars сколько из неё занимают шапка и строка ввода.
     */
    fun room(width: Float, height: Float, bars: Float): Room {
        val free = width - SIDE
        if (minOf(width, height) < TABLET) return minOf(free, height / 2).coerceIn(200f, 420f).let { Room(it, Float.POSITIVE_INFINITY, it) }
        return Room(free, (height - bars) * 0.9f, minOf(free, LONGEST_LINE))
    }

    /** Сколько плиток в ряду галереи: на телефоне три, на планшете столько, чтобы они не стали огромными. */
    fun columns(width: Float, height: Float): Int = if (minOf(width, height) < TABLET) 3 else maxOf(4, (width / 200).toInt())
}

/** Раскладывает несколько снимков в один блок без пустот, как альбомы в Telegram. */
object Mosaic {
    /** Больше снимков в одном альбоме Telegram не показывает. */
    const val MOST = 10
    private const val GAP = 2f
    private const val LOWEST = 70f
    private const val MOST_IN_LINE = 4
    private const val MOST_LINES = 4

    /** Уже этого одиночный снимок на планшете не бывает: вертикальному, как на телефоне, бока закрывает размытый фон. */
    private const val NARROWEST = 420f

    /** На широком экране в ряд помещается больше снимков: каждый примерно такой ширины. */
    private const val CELL = 170f

    data class Place(val x: Float, val y: Float, val width: Float, val height: Float)

    /** Места снимков и размер всего блока. */
    class Layout(val places: List<Place>, val width: Float, val height: Float)

    /**
     * @param ratios ширина к высоте у каждого снимка.
     * @param width ширина блока.
     * @param height выше блок не бывает: он уже, чем [width], если иначе не поместится. Без ограничения — как на телефоне.
     */
    fun lay(ratios: List<Float>, width: Float, height: Float = Float.POSITIVE_INFINITY): Layout = when {
        ratios.size == 1 -> one(ratios[0], width, height)
        height.isInfinite() -> many(ratios, width)
        else -> fit(ratios, width, height)
    }

    /**
     * Одиночный снимок занимает всю ширину, поэтому сообщения в ленте одного размера. Очень высоким он не бывает: такой стоит
     * посередине целиком, а место по бокам закрывает размытый фон.
     */
    private fun one(ratio: Float, width: Float, height: Float): Layout {
        val tall = (width / ratio).coerceIn(90f, width * 1.35f)
        val place = if (tall <= height) Place(0f, 0f, width, tall.roundToInt().toFloat())
        else Place(0f, 0f, (height * ratio).coerceIn(minOf(NARROWEST, width), width).roundToInt().toFloat(), height.roundToInt().toFloat())
        return Layout(listOf(place), place.width, place.height)
    }

    /** Планшет: альбом растягивается в ширину и, если надо, сужается, чтобы весь поместиться на экране. */
    private fun fit(ratios: List<Float>, width: Float, height: Float): Layout {
        // Сколько снимков бывает в ряду, решает весь экран: сужаясь, альбом не должен терять ряды пошире.
        val inLine = maxOf(MOST_IN_LINE, (width / CELL).toInt())
        var across = width
        while (true) {
            val layout = many(ratios, across, height, inLine)
            if (layout.height <= height || across <= width * 0.4f) return layout
            across = maxOf(width * 0.4f, across * 0.95f)
        }
    }

    /** @param limit выше этого альбом не складывается, пока есть другой способ. */
    private fun many(ratios: List<Float>, width: Float, limit: Float = Float.POSITIVE_INFINITY, inLine: Int = MOST_IN_LINE): Layout {
        // Очень длинные снимки слегка обрезаются, иначе они сломали бы весь ряд.
        val wide = ratios.average() > 1.1
        val shapes = ratios.map { if (wide) it.coerceIn(1f, 2.75f) else it.coerceIn(0.667f, 1f) }
        fun heights(lines: List<Int>): List<Float> {
            var from = 0
            return lines.map { count -> ((width - GAP * (count - 1)) / shapes.subList(from, from + count).sum()).also { from += count } }
        }
        val all = splits(shapes.size, MOST_LINES, inLine)
        val ways = if (limit.isInfinite()) all else all.filter { lines -> heights(lines).sum() + GAP * (lines.size - 1) <= limit + 1 }.ifEmpty { all }
        val best = ways.minBy { lines ->
            val heights = heights(lines)
            var badness = abs(heights.sum() + GAP * (lines.size - 1) - minOf(limit, width * 4 / 3))
            // Низкие ряды и ряды, которые книзу редеют, смотрятся хуже.
            if (heights.any { it < LOWEST }) badness *= 1.5f
            if (lines.zipWithNext().any { (a, b) -> a > b }) badness *= 1.5f
            badness
        }
        val places = ArrayList<Place>()
        var top = 0f
        for ((count, height) in best.zip(heights(best))) {
            var left = 0f
            for (i in 0 until count) {
                // Последний в ряду доходит ровно до края.
                val across = if (i == count - 1) width - left else (shapes[places.size] * height).roundToInt().toFloat()
                places += Place(left, top, across, height.roundToInt().toFloat())
                left += across + GAP
            }
            top += height.roundToInt() + GAP
        }
        return Layout(places, width, top - GAP)
    }

    /** Все способы разбить снимки на ряды. */
    private fun splits(count: Int, lines: Int, inLine: Int): List<List<Int>> = when {
        count == 0 -> listOf(emptyList())
        lines == 0 -> emptyList()
        else -> (1..minOf(count, inLine)).flatMap { first -> splits(count - first, lines - 1, inLine).map { listOf(first) + it } }
    }
}
