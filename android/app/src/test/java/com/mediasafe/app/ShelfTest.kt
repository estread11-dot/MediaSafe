package com.mediasafe.app

import com.mediasafe.app.storage.Section
import com.mediasafe.app.storage.SortBy
import com.mediasafe.app.ui.Contents
import com.mediasafe.app.ui.Feed
import com.mediasafe.app.ui.FeedRow
import com.mediasafe.app.ui.InfoTab
import com.mediasafe.app.ui.Line
import com.mediasafe.app.ui.Mosaic
import com.mediasafe.app.ui.turnsOn
import com.mediasafe.app.ui.Places
import com.mediasafe.app.ui.Seen
import com.mediasafe.app.ui.Shelves
import com.mediasafe.app.ui.Tile
import com.mediasafe.app.ui.Words
import com.mediasafe.app.ui.count
import com.mediasafe.app.vault.Addresses
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.CategoryCard
import com.mediasafe.app.vault.Held
import com.mediasafe.app.vault.ItemCard
import com.mediasafe.app.vault.ItemType
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.YearMonth
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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

    private fun names(search: String) = Shelves.find(listOf(archive), -1, null, search, today = today).sortedByDescending { it.item.created.toInstant() }.joinToString { it.item.name }

    private fun shown(contents: Contents, tab: InfoTab) = contents.of(tab).joinToString { it.item.name }

    @Test
    fun `вкладки сведений такие же, как в профиле Telegram`() {
        fun contents(category: String? = null, sort: SortBy = SortBy.DATE, backwards: Boolean = false) = Contents.of(archive, category, sort, backwards)
        // Фото и видео вместе, и видны только те вкладки, в которых что-то есть.
        val whole = contents()
        assertEquals(listOf(InfoTab.MEDIA, InfoTab.FILES), whole.tabs)
        assertEquals("Лиса 10.jpg, Лиса 9.jpg, Прыжок.mp4, Пёс.jpg", shown(whole, InfoTab.MEDIA))
        assertEquals(listOf("3 фотографии, 1 видео", "1 файл"), whole.tabs.map(whole::words))
        assertEquals("Лиса 9.jpg, Прыжок.mp4, Пёс.jpg, Лиса 10.jpg", shown(contents(sort = SortBy.NAME), InfoTab.MEDIA))
        assertEquals("Лиса 10.jpg, Пёс.jpg, Лиса 9.jpg, Прыжок.mp4", shown(contents(sort = SortBy.SIZE, backwards = true), InfoTab.MEDIA))
        assertEquals("Пёс.jpg", shown(contents("псы"), InfoTab.MEDIA))
        assertEquals("1 фотография", contents("псы").words(InfoTab.MEDIA))
        assertEquals(listOf(InfoTab.FILES), contents("").tabs)

        // Ссылки собираются и из сообщений, и из подписей: по строке на каждую.
        fun note(id: String, text: String, category: String = "") = ItemCard(id, at = day("2026-12-26"), name = ItemCard.NOTE_NAME, mime = ItemCard.NOTE_MIME, created = day("2026-12-26"), category = category, comment = text)
        val linked = Contents.of(archive.with(note("а", "vk.com/example и youtube.com/@EXAMPLE"), "а").with(note("б", "https://example.org/fox", "лисы"), "б"), null, SortBy.DATE, false)
        assertEquals(listOf(InfoTab.MEDIA, InfoTab.FILES, InfoTab.LINKS, InfoTab.NOTES), linked.tabs)
        assertEquals(listOf("vk.com", "youtube.com", "example.org"), linked.links.map { it.address.host })
        assertEquals(listOf("vk.com/example и youtube.com/@EXAMPLE", "vk.com/example и youtube.com/@EXAMPLE", ""), linked.links.map { it.around })
        assertEquals(listOf("3 ссылки", "2 сообщения"), listOf(InfoTab.LINKS, InfoTab.NOTES).map(linked::words))
        assertEquals(3, linked.links.map { it.key }.distinct().size)
    }

    @Test
    fun `ссылки узнаются так же, как на компьютере`() {
        for ((text, urls) in listOf(
            "https://t.me/example" to listOf("https://t.me/example"),
            "Канал о птицах! youtube.com/@EXAMPLE vk.com/example_channel" to listOf("https://youtube.com/@EXAMPLE", "https://vk.com/example_channel"),
            "Смотри (https://ru.wikipedia.org/wiki/Лиса_(животное))." to listOf("https://ru.wikipedia.org/wiki/Лиса_(животное)"),
            "Сайт: http://example.org/a?b=1&c=2#d, а ещё www.example.com!" to listOf("http://example.org/a?b=1&c=2#d", "https://www.example.com"),
            "«https://example.com/путь»" to listOf("https://example.com/путь"),
            "Правительство.рф" to listOf("https://Правительство.рф"),
            "https://192.168.0.1/admin" to listOf("https://192.168.0.1/admin"),
            "Пишите на fox@example.com" to emptyList(), "Лиса спит.Река течёт" to emptyList(), "Видео.mp4 и Маршрут.pdf" to emptyList(),
            "Версия 1.5.2 вышла 30.12.2026, 3.14" to emptyList(), "Обычный текст" to emptyList(), "https://" to emptyList(), "" to emptyList(),
        )) {
            val found = Addresses.find(text)
            assertEquals("«$text»", urls, found.map { it.url })
            found.forEach { assertTrue(it.url.endsWith(text.substring(it.start, it.end))) }
        }
        assertEquals("example.com", Addresses.find("www.example.com/a").single().host)
        assertEquals(emptyList<Any>(), Addresses.find("слово-".repeat(3000) + ". " + "a".repeat(20_000) + "." + "b".repeat(20_000)))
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
        // Одиночные снимки все одной ширины. Высокий не выше полутора ширин, а панорама не превращается в полоску.
        for ((ratio, height) in listOf(16 / 9f to 169f, 4 / 3f to 225f, 1f to 300f, 3 / 4f to 400f, 9 / 16f to 405f, 0.2f to 405f, 10f to 90f))
            assertEquals(Mosaic.Place(0f, 0f, 300f, height), Mosaic.lay(listOf(ratio), 300f).places.single())
    }

    @Test
    fun `на планшете лента во всю ширину, а на телефоне прежняя`() {
        // Телефон стоя и боком: как было всегда.
        assertEquals(282f, Feed.room(360f, 800f, 120f).picture, 0.01f)
        assertEquals(333f, Feed.room(411f, 890f, 130f).let { it.picture.also { width -> assertEquals(width, it.text, 0f) } }, 0.01f)
        assertEquals(200f, Feed.room(800f, 360f, 120f).picture, 0.01f)
        assertEquals(Float.POSITIVE_INFINITY, Feed.room(411f, 890f, 130f).height, 0f)
        assertEquals(listOf(3, 3), listOf(Feed.columns(411f, 890f), Feed.columns(890f, 411f)))
        // Планшет стоя и боком.
        assertEquals(Feed.Room(722f, 1035f, 640f), Feed.room(800f, 1280f, 130f))
        assertEquals(1202f, Feed.room(1280f, 800f, 130f).picture, 0.01f)
        assertEquals(listOf(4, 6), listOf(Feed.columns(800f, 1280f), Feed.columns(1280f, 800f)))
    }

    @Test
    fun `на планшете снимки и альбомы помещаются на экране целиком`() {
        for ((width, height) in listOf(722f to 1035f, 1202f to 603f)) {
            for (ratio in listOf(0.3f, 9 / 16f, 3 / 4f, 1f, 4 / 3f, 16 / 9f, 3f)) {
                val place = Mosaic.lay(listOf(ratio), width, height).places.single()
                assertTrue("$ratio в $width×$height", place.width <= width && place.height <= height)
                // Снимок растёт, пока не упрётся в ширину или высоту.
                assertTrue("$ratio в $width×$height мелкий", place.width > width - 1 || place.height > height - 1)
                // Вертикальный не уже телефонного: бока закроет размытый фон. Остальные целиком и без полей.
                assertTrue("$ratio в $width×$height узкий", place.width >= 420f)
                if (ratio >= 0.75f) assertEquals(ratio, place.width / place.height, 0.01f)
            }
            for (count in 2..Mosaic.MOST) for (ratio in listOf(9 / 16f, 1f, 16 / 9f)) {
                val layout = Mosaic.lay(List(count) { ratio }, width, height)
                assertTrue("альбом из $count: ${layout.width}×${layout.height}", layout.height <= height + 1 && layout.width <= width)
                for ((_, line) in layout.places.groupBy { it.y }) assertEquals(layout.width, line.last().x + line.last().width, 0.01f)
                // Боком альбом тоже становится шире телефонного.
                if (width > height) assertTrue("узкий альбом из $count: ${layout.width}", layout.width >= 420f)
            }
        }
    }

    @Test
    fun `горизонтальное видео ложится только на стоящем экране`() {
        for ((width, height) in listOf(1080 to 2400, 1600 to 2560)) {
            assertEquals(listOf(true, true, false, false, false), listOf(16 / 9f, 21 / 9f, 1f, 1.1f, 9 / 16f).map { turnsOn(it, width, height) })
            // Экран уже лежит: горизонтальному и так просторно, а вертикальное не переворачивается.
            assertEquals(listOf(false, false), listOf(16 / 9f, 9 / 16f).map { turnsOn(it, height, width) })
        }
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
