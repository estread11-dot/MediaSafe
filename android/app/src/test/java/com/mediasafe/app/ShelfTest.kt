package com.mediasafe.app

import com.mediasafe.app.storage.Options
import com.mediasafe.app.storage.SortBy
import com.mediasafe.app.ui.ShelfRow
import com.mediasafe.app.ui.Shelves
import com.mediasafe.app.ui.Words
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.CategoryCard
import com.mediasafe.app.vault.ItemCard
import com.mediasafe.app.vault.ItemType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.OffsetDateTime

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
        Shelves.lay(listOf(archive), -1, category, search, options, today).filterIsInstance<ShelfRow.Item>().joinToString { it.tile.item.name }

    private fun headings(options: Options) = Shelves.lay(listOf(archive), null, null, "", options, today).filterIsInstance<ShelfRow.Heading>().map { it.text }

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

    @Test
    fun `слова и числа`() {
        assertEquals(listOf("1 материал", "2 материала", "5 материалов", "11 материалов", "21 материал"), listOf(1, 2, 5, 11, 21).map(Words::items))
        assertEquals(listOf("0:07", "1:01:01", "12:05"), listOf(7.9, 3661.0, 725.0).map(Words::length))
        assertEquals(listOf("512 Б", "1,5 МБ", "22,4 МБ", "2 ГБ"), listOf(512L, 1_572_864, 23_488_102, 2L shl 30).map(Words::size))
        fun typed(text: String) = Words.parseDate(text)?.let(Words::typed)
        assertEquals("26.12.2026 00:00", typed("26.12.2026"))
        assertEquals("06.01.2026 09:05", typed(" 6.1.26 9:05 "))
        assertEquals("26.12.2026 15:30", typed("26.12.2026, 15:30"))
        assertNull(typed("31.02.2026"))
        assertNull(typed("вчера"))
    }
}
