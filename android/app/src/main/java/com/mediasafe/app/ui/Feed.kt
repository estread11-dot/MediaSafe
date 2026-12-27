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

    /**
     * Сообщение с материалом или с целым альбомом.
     *
     * @param tiles материалы от старых к новым.
     * @param showsName над сообщением стоит название категории.
     * @param isLast последнее в ряду подряд идущих: у него хвостик.
     */
    data class Message(override val day: LocalDate, val tiles: List<Tile>, val time: String, val showsName: Boolean, val isLast: Boolean) : FeedRow {
        override val key get() = tiles[0].key
        val isPicture get() = tiles[0].isVisual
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
    /** Снимки, добавленные вместе, показываются альбомом. */
    private val ALBUM_GAP = Duration.ofSeconds(60)

    /** После такого перерыва сообщения стоят отдельно. */
    private val SERIES_GAP = Duration.ofMinutes(15)

    /** Материал и когда его добавили: в большом архиве пересчитывать это каждый раз дорого. */
    private class Came(val tile: Tile, val at: LocalDateTime)

    /**
     * @param found материалы в любом порядке.
     * @param named подписывать категории: лента показывает всю группу.
     */
    fun lay(found: List<Tile>, named: Boolean, today: LocalDate = LocalDate.now()): List<FeedRow> {
        val tiles = found.map { Came(it, it.added) }.sortedWith(compareBy<Came> { it.at }.thenBy { it.tile.item.id })
        val rows = ArrayList<FeedRow>(tiles.size + 16)
        var last: FeedRow.Message? = null
        var at = 0
        while (at < tiles.size) {
            val first = tiles[at]
            val day = first.at.toLocalDate()
            var count = 1
            while (count < Mosaic.MOST && at + count < tiles.size && areTogether(first, tiles[at + count - 1], tiles[at + count])) count++
            val before = last
            val goesOn = before != null && before.day == day && before.tiles[0].let { it.chatId == first.tile.chatId && it.category == first.tile.category } && Duration.between(tiles[at - 1].at, first.at) < SERIES_GAP
            if (before != null) rows[rows.lastIndex] = before.copy(isLast = !goesOn)
            if (before == null || before.day != day) rows += FeedRow.Day(day, Words.day(day, today))
            last = FeedRow.Message(day, tiles.subList(at, at + count).map { it.tile }, Words.clock(tiles[at + count - 1].at), named && !goesOn && first.tile.category.isNotEmpty(), true)
            rows += last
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
}

/** Раскладывает несколько снимков в один блок без пустот, как альбомы в Telegram. */
object Mosaic {
    /** Больше снимков в одном альбоме Telegram не показывает. */
    const val MOST = 10
    private const val GAP = 2f
    private const val LOWEST = 70f
    private const val MOST_IN_LINE = 4
    private const val MOST_LINES = 4

    data class Place(val x: Float, val y: Float, val width: Float, val height: Float)

    /** Места снимков и размер всего блока. */
    class Layout(val places: List<Place>, val width: Float, val height: Float)

    /**
     * @param ratios ширина к высоте у каждого снимка.
     * @param width ширина блока.
     */
    fun lay(ratios: List<Float>, width: Float): Layout = if (ratios.size == 1) one(ratios[0], width) else many(ratios, width)

    /** Одиночный снимок показывается целиком, но не выше, чем полторы ширины, и не уже, чем нужно для времени под ним. */
    private fun one(ratio: Float, width: Float): Layout {
        val highest = width * 1.35f
        val fit = minOf(width, highest * ratio)
        val place = Place(0f, 0f, fit.coerceIn(150f, width).roundToInt().toFloat(), (fit / ratio).coerceIn(90f, highest).roundToInt().toFloat())
        return Layout(listOf(place), place.width, place.height)
    }

    private fun many(ratios: List<Float>, width: Float): Layout {
        // Очень длинные снимки слегка обрезаются, иначе они сломали бы весь ряд.
        val wide = ratios.average() > 1.1
        val shapes = ratios.map { if (wide) it.coerceIn(1f, 2.75f) else it.coerceIn(0.667f, 1f) }
        fun heights(lines: List<Int>): List<Float> {
            var from = 0
            return lines.map { count -> ((width - GAP * (count - 1)) / shapes.subList(from, from + count).sum()).also { from += count } }
        }
        val best = splits(shapes.size, MOST_LINES).minBy { lines ->
            val heights = heights(lines)
            var badness = abs(heights.sum() + GAP * (lines.size - 1) - width * 4 / 3)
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
    private fun splits(count: Int, lines: Int): List<List<Int>> = when {
        count == 0 -> listOf(emptyList())
        lines == 0 -> emptyList()
        else -> (1..minOf(count, MOST_IN_LINE)).flatMap { first -> splits(count - first, lines - 1).map { listOf(first) + it } }
    }
}
