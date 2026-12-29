package com.mediasafe.app

import com.mediasafe.app.storage.Options
import com.mediasafe.app.storage.Section
import com.mediasafe.app.storage.SortBy
import com.mediasafe.app.ui.Feed
import com.mediasafe.app.ui.FeedRow
import com.mediasafe.app.ui.Line
import com.mediasafe.app.ui.Mosaic
import com.mediasafe.app.ui.Places
import com.mediasafe.app.ui.Seen
import com.mediasafe.app.ui.ShelfRow
import com.mediasafe.app.ui.Shelves
import com.mediasafe.app.ui.Tile
import com.mediasafe.app.ui.Words
import com.mediasafe.app.ui.count
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.CategoryCard
import com.mediasafe.app.vault.Held
import com.mediasafe.app.vault.ItemCard
import com.mediasafe.app.vault.ItemType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.YearMonth
import java.time.ZoneId

class ShelfTest {
    private val today = LocalDate.of(2026, 12, 26)
    private fun day(text: String) = OffsetDateTime.parse(text + "T12:00:00+03:00")

    private val archive = Archive(-1, "Мой архив").with(
        listOf(CategoryCard("лисы", at = day("2026-12-01"), name = "Лисы") to "a", CategoryCard("псы", at = day("2026-12-01"), name = "Собаки") to "b") + listOf(
            listOf("Лиса 10.jpg", "лисы", "у реки", "2026-12-25", "5000"), listOf("Лиса 9.jpg", "лисы", "", "2026-12-20", "7000"), listOf("Прыжок.mp4", "лисы", "Лисёнок прыгает", "2026-11-03", "90000"),
            listOf("Пёс.jpg", "псы", "", "2025-05-06", "6000"), listOf("Записка.txt", "", "", "2024-01-02", "300"),
        ).map { (name, category, comment, date, size) ->
            val type = when (name.substringAfter('.')) { "jpg" -> ItemType.PHOTO; "mp4" -> ItemType.VIDEO; else -> ItemType.FILE }
            ItemCard(name, at = day(date), name = name, type = type, size = size.toLong(), created = day(date), category = category, comment = comment) to name
        },
    )

    private fun names(search: String = "", category: String? = null, options: Options = Options()) =
        Shelves.lay(listOf(archive), -1, category, search, options, today = today).filterIsInstance<ShelfRow.Item>().joinToString { it.tile.item.name }

    private fun headings(options: Options) = Shelves.lay(listOf(archive), null, null, "", options, today = today).filterIsInstance<ShelfRow.Heading>().map { it.text }

    @Test
    fun `порядок и заголовки`() {
        assertEquals("Лиса 10.jpg, Лиса 9.jpg, Прыжок.mp4, Пёс.jpg, Записка.txt", names())
        assertEquals(listOf("Декабрь", "Ноябрь", "Май 2025", "Январь 2024"), headings(Options()))
        assertEquals("Записка.txt, Лиса 9.jpg, Лиса 10.jpg, Пёс.jpg, Прыжок.mp4", names(options = Options(sort = SortBy.NAME)))
        assertEquals("Записка.txt, Лиса 10.jpg, Пёс.jpg, Лиса 9.jpg, Прыжок.mp4", names(options = Options(sort = SortBy.SIZE, sortBackwards = true)))
        assertEquals(listOf("Фото", "Видео", "Файл"), headings(Options(sort = SortBy.TYPE)))
        assertEquals("Записка.txt", names(category = ""))
        assertEquals("Пёс.jpg", names(category = "псы"))
    }

    @Test
    fun `поиск такой же, как на компьютере`() {
        for ((text, found) in listOf(
            "река" to "", "реки" to "Лиса 10.jpg", "лисенок" to "Прыжок.mp4", "ЛИСЫ" to "Лиса 10.jpg, Лиса 9.jpg, Прыжок.mp4", "собаки" to "Пёс.jpg", "пес" to "Пёс.jpg",
            "06.05.2025" to "Пёс.jpg", "6 мая 2025" to "Пёс.jpg", "ноябрь" to "Прыжок.mp4", "декабрь лиса" to "Лиса 10.jpg, Лиса 9.jpg", "2024" to "Записка.txt", "видео" to "Прыжок.mp4", "вчера" to "Лиса 10.jpg",
        )) assertEquals("«$text»", found, names(text))
    }

    /** Материал, добавленный в этот миг. */
    private fun added(name: String, moment: String, category: String = "", comment: String = "", width: Int = 4000, height: Int = 3000): Tile {
        val type = if (name.endsWith("mp3")) ItemType.AUDIO else if (name.endsWith(".mp4")) ItemType.VIDEO else ItemType.PHOTO
        return Tile(-1, Held(ItemCard(name, at = day("2026-12-26"), name = name, type = type, created = day("2020-01-01"), added = LocalDateTime.parse(moment).atZone(ZoneId.systemDefault()).toOffsetDateTime(), category = category, comment = comment, width = width, height = height, thumb = if (type == ItemType.AUDIO) 0 else 100), name), category)
    }

    private fun show(row: FeedRow) = when (row) {
        is FeedRow.Day -> row.text
        is FeedRow.Message -> row.tiles.joinToString("+") { it.item.name.substringBefore('.') } + " " + row.time
    }

    @Test
    fun `лента идёт днями, снимки по одному или альбомами`() {
        val tiles = listOf(
            added("6.jpg", "2026-12-26T18:00:00", "Лисы"), added("1.jpg", "2025-12-25T10:00:00", "Лисы"), added("2.jpg", "2026-12-25T10:00:00", "Лисы"), added("3.jpg", "2026-12-25T10:00:40", "Лисы"),
            added("песня.mp3", "2026-12-25T10:01:00", "Лисы"), added("4.jpg", "2026-12-25T10:05:00", "Собаки"), added("5.jpg", "2026-12-25T10:05:30", "Собаки", "другая подпись"),
        )
        // Обычно каждое фото и видео идёт отдельным сообщением, как в канале.
        assertEquals(
            listOf("25 декабря 2025", "1 10:00", "25 декабря", "2 10:00", "3 10:00", "песня 10:01", "4 10:05", "5 10:05", "26 декабря", "6 18:00"),
            Feed.lay(tiles, grouped = false, today = today).map(::show),
        )
        val rows = Feed.lay(tiles, grouped = true, today = today)
        assertEquals(listOf("25 декабря 2025", "1 10:00", "25 декабря", "2+3 10:00", "песня 10:01", "4 10:05", "5 10:05", "26 декабря", "6 18:00"), rows.map(::show))
        assertEquals(rows.size, rows.map { it.key }.distinct().size)
        // Календарь ведёт на выбранный день, а если он пуст, на ближайший следующий.
        assertEquals(listOf(0, 2, 2, 7, 7), listOf("2025-12-25", "2026-01-02", "2026-12-25", "2026-12-26", "2027-01-02").map { Feed.placeOf(rows, LocalDate.parse(it)) })
        val days = Feed.days(rows.filterIsInstance<FeedRow.Message>().flatMap { it.tiles })
        assertEquals(listOf(1, 5, 1), days.toSortedMap().values.map { it.count })
        assertEquals("2.jpg", days.getValue(LocalDate.parse("2026-12-25")).picture!!.item.name)
        // Картинки видео спрятаны: день показывает первую фотографию, а если её нет, то ничего.
        val videos = listOf(added("7.mp4", "2026-12-24T09:00:00", "Лисы"), added("8.jpg", "2026-12-24T09:30:00", "Лисы"), added("9.mp4", "2026-12-23T09:00:00", "Лисы"))
        fun pictures(hide: Boolean) = Feed.days(videos, hide).toSortedMap().values.map { it.picture?.item?.name }
        assertEquals(listOf("9.mp4", "7.mp4"), pictures(hide = false))
        assertEquals(listOf(null, "8.jpg"), pictures(hide = true))
        // В одном альбоме не больше десяти снимков.
        val many = Feed.lay((10..33).map { added("$it.jpg", "2026-12-25T10:00:$it") }, grouped = true, today = today)
        assertEquals(listOf(10, 10, 4), many.filterIsInstance<FeedRow.Message>().map { it.tiles.size })
    }

    @Test
    fun `разделы оставляют материалы одного вида`() {
        val note = ItemCard("з", at = day("2026-12-26"), name = ItemCard.NOTE_NAME, mime = ItemCard.NOTE_MIME, created = day("2026-12-26"), category = "лисы", comment = "Покормить лис\nвечером")
        val whole = archive.with(note, "з")
        fun names(section: Section, search: String = "") = Shelves.find(listOf(whole), -1, null, search, section, today).map { it.item.id }.sorted().joinToString()
        assertEquals("Лиса 10.jpg, Лиса 9.jpg, Пёс.jpg", names(Section.PHOTOS))
        assertEquals("Прыжок.mp4", names(Section.VIDEOS))
        assertEquals("", names(Section.MUSIC))
        assertEquals("Записка.txt", names(Section.FILES))
        assertEquals("з", names(Section.NOTES))
        // Сообщение находится по словам и по тому, что это сообщение, но не как файл.
        assertEquals(listOf("з", "з", "Записка.txt"), listOf("покормить", "сообщение", "файл").map { names(Section.ALL, it) })
        assertEquals(mapOf(Section.ALL to 6, Section.PHOTOS to 3, Section.VIDEOS to 1, Section.MUSIC to 0, Section.FILES to 1, Section.NOTES to 1), Places.totals(listOf(whole)))
        assertEquals(4, Places.totals(listOf(whole), category = "лисы")[Section.ALL])

        // Список чатов: группа, под ней категории, у каждого последнее, число и сколько ещё не отправлено.
        fun rows(section: Section) = Places.lay(listOf(whole), section, setOf("з")).map { "${it.title} ${it.count}/${it.waiting} ${it.last?.preview} [${it.last?.category}]" }
        assertEquals(listOf("Мой архив 6/1 Покормить лис вечером [Лисы]", "Лисы 4/1 Покормить лис вечером [Лисы]", "Собаки 1/0 Фотография [Собаки]", "Без категории 1/0 Записка.txt []"), rows(Section.ALL))
        assertEquals(listOf("Мой архив 1/0 Лисёнок прыгает [Лисы]", "Лисы 1/0 Лисёнок прыгает [Лисы]"), rows(Section.VIDEOS))
        assertEquals(listOf("Мой архив 0/0 null [null]"), rows(Section.MUSIC))
    }

    @Test
    fun `ползунок знает, где лента, и ведёт туда, куда его потянули`() {
        // Десять строк по сто, на экране помещается три с половиной.
        fun seen(from: Int) = Seen.of((0 until 10).map { Line(it, it * 100 - from, 100) }.filter { it.offset < 350 && it.offset + 100 > 0 }, 10, 350)!!
        assertEquals(listOf(0f, 0.5f, 1f), listOf(0, 325, 650).map { seen(it).place })
        assertEquals(0.35f, seen(0).share, 0.001f)
        for (place in listOf(0f, 0.13f, 0.5f, 0.9f, 1f)) seen(100).at(place).let { (index, offset) -> assertEquals(place * 650, index * 100f + offset, 1f) }
        // Всё видно целиком: листать нечего, и ползунка нет.
        assertNull(Seen.of((0 until 3).map { Line(it, it * 100, 100) }, 3, 350))
        assertNull(Seen.of(emptyList(), 0, 350))
        // Одна картинка выше экрана: ползунок всё равно нужен.
        assertEquals(listOf(0f, 1f), listOf(0, -450).map { Seen.of(listOf(Line(0, it, 800)), 1, 350)!!.place })
    }

    @Test
    fun `альбом складывается без пустот`() {
        for (count in 2..Mosaic.MOST) for (ratio in listOf(0.5f, 1f, 1.5f, 4f)) {
            val layout = Mosaic.lay(List(count) { if (it % 3 == 1) 1.2f else ratio }, 300f)
            assertEquals(count, layout.places.size)
            for ((top, line) in layout.places.groupBy { it.y }) {
                assertEquals("ряд $top из $count", 300f, line.last().x + line.last().width, 0.01f)
                line.zipWithNext { a, b -> assertEquals(a.x + a.width + 2, b.x, 0.01f) }
                assertEquals(1, line.map { it.height }.distinct().size)
            }
            assertEquals(layout.height, layout.places.maxOf { it.y + it.height }, 0.01f)
        }
        // Одиночный снимок виден целиком, но панорама и узкий скриншот не ломают ленту.
        assertEquals(Mosaic.Place(0f, 0f, 300f, 225f), Mosaic.lay(listOf(4 / 3f), 300f).places.single())
        assertEquals(300f to 405f, Mosaic.lay(listOf(0.5f), 300f).let { maxOf(it.width, 300f) to it.height })
        assertEquals(90f, Mosaic.lay(listOf(10f), 300f).height)
    }

    @Test
    fun `день понимается, как бы его ни написали`() {
        fun parsed(text: String) = Words.parseDay(text, today)?.let { "${it.day}${if (it.anyYear) " любой год" else ""}" }
        for ((text, day) in listOf(
            "2 января 2027" to "2027-01-02", "2.01.2027" to "2027-01-02", "02.01.27" to "2027-01-02", "26 декабря" to "2026-12-26 любой год", "2.01" to "2026-01-02 любой год",
            "27 декабря" to "2025-12-27 любой год", "29 февраля" to "2024-02-29 любой год", "2 Января 2027 года" to "2027-01-02", "5 май 2026 г." to "2026-05-05", "31.02.2026" to null, "лисы" to null, "2" to null, "12 лис" to null,
        )) assertEquals("«$text»", day, parsed(text))
        assertEquals("Декабрь 2026", Words.monthAndYear(YearMonth.of(2026, 12)))
        // «2 января» не находит всё, где просто есть двойка и январь.
        val archive = Archive(-1, "Мой архив").with(
            listOf("2026-01-02", "2026-01-12", "2025-01-02").map { date -> ItemCard(date, at = day("2026-02-01"), name = "$date.jpg", created = day(date), added = day(date)) to date },
        )
        fun found(text: String) = Shelves.find(listOf(archive), null, null, text, today = today).map { it.item.id }.sorted()
        assertEquals(listOf("2026-01-02"), found("2 января 2026"))
        assertEquals(listOf("2025-01-02", "2026-01-02"), found("2 января"))
        assertEquals(listOf("2025-01-02", "2026-01-02", "2026-01-12"), found("январь"))
    }

    @Test
    fun `слова и числа`() {
        assertEquals(listOf("1 материал", "2 материала", "5 материалов", "11 материалов", "21 материал"), listOf(1, 2, 5, 11, 21).map(Words::items))
        assertEquals(listOf("0:07", "1:01:01", "12:05"), listOf(7.9, 3661.0, 725.0).map(Words::length))
        assertEquals(listOf("512 Б", "1,5 МБ", "22,4 МБ", "2 ГБ"), listOf(512L, 1_572_864, 23_488_102, 2L shl 30).map(Words::size))
        assertEquals(listOf("999", "1K", "1,2K", "99,9K", "120K"), listOf(999, 1000, 1290, 99_999, 120_500).map(Words::badge))
        assertEquals(listOf("+7 999 000 00 01", "+375291234567"), listOf("79990000001", "375291234567").map(Words::phone))
        assertEquals(listOf("15:30", "пт", "19.12.26"), listOf("2026-12-26T15:30", "2026-12-25T15:30", "2026-12-19T15:30").map { Words.recent(LocalDateTime.parse(it), today) })
        assertEquals(listOf("1 фотография", "2 видео", "5 аудиофайлов", "3 файла", "21 сообщение"), listOf(Section.PHOTOS to 1, Section.VIDEOS to 2, Section.MUSIC to 5, Section.FILES to 3, Section.NOTES to 21).map { (section, number) -> section.count(number) })
        fun typed(text: String) = Words.parseDate(text)?.let(Words::typed)
        assertEquals("26.12.2026 00:00", typed("26.12.2026"))
        assertEquals("06.01.2026 09:05", typed(" 6.1.26 9:05 "))
        assertEquals("26.12.2026 15:30", typed("26.12.2026, 15:30"))
        assertNull(typed("31.02.2026"))
        assertNull(typed("вчера"))
    }
}
