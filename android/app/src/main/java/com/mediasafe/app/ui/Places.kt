package com.mediasafe.app.ui

import com.mediasafe.app.storage.Section
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.Held
import com.mediasafe.app.vault.ItemCard
import com.mediasafe.app.vault.ItemType

/** Вкладка со всеми чатами или с материалами одного вида. */
val Section.title get() = when (this) {
    Section.ALL -> "Все чаты"
    Section.PHOTOS -> "Фото"
    Section.VIDEOS -> "Видео"
    Section.MUSIC -> "Музыка"
    Section.FILES -> "Файлы"
    Section.NOTES -> "Сообщения"
}

/** «245 фотографий», «3 сообщения». */
fun Section.count(number: Int) = when (this) {
    Section.ALL -> Words.items(number)
    Section.PHOTOS -> Words.photos(number)
    Section.VIDEOS -> Words.videos(number)
    Section.MUSIC -> Words.songs(number)
    Section.FILES -> Words.files(number)
    Section.NOTES -> Words.notes(number)
}

/**
 * Строка в списке, как чат в Telegram: группа или её категория.
 *
 * @param category номер категории, пустая строка — без категории, null — вся группа.
 * @param waiting сколько материалов ещё не отправлено.
 * @param last последний материал: его видно под названием.
 */
data class PlaceRow(val chatId: Long, val category: String?, val title: String, val count: Int, val waiting: Int, val last: Tile?) {
    val key get() = "$chatId/${category ?: "*"}"
    val isGroup get() = category == null
}

/** Список чатов: группы, а под каждой её категории. */
object Places {
    private class Tally {
        var count = 0
        var waiting = 0
        var last: Held<ItemCard>? = null

        fun take(held: Held<ItemCard>, waits: Boolean) {
            count++
            if (waits) waiting++
            if (last.let { it == null || held.card.addedAt > it.card.addedAt }) last = held
        }
    }

    /**
     * @param section если выбран раздел, считаются только его материалы, а пустые категории не показываются.
     * @param waiting номера материалов, которые ещё не отправлены.
     */
    fun lay(archives: List<Archive>, section: Section, waiting: Set<String>): List<PlaceRow> = archives.flatMap { archive ->
        val whole = Tally()
        val parts = HashMap<String, Tally>()
        for (held in archive.items.values) {
            if (section != Section.ALL && held.card.section != section) continue
            val waits = held.card.id in waiting
            whole.take(held, waits)
            parts.getOrPut(archive.categoryOf(held.card)) { Tally() }.take(held, waits)
        }
        fun row(category: String?, title: String, tally: Tally) = PlaceRow(
            archive.chatId, category, title, tally.count, tally.waiting,
            tally.last?.let { Tile(archive.chatId, it, archive.categories[archive.categoryOf(it.card)]?.card?.name.orEmpty()) },
        )
        val live = archive.liveCategories
        buildList {
            add(row(null, archive.title, whole))
            for (known in live) if (section == Section.ALL || known.id in parts) add(row(known.id, known.name, parts[known.id] ?: Tally()))
            if (live.isNotEmpty()) parts[""]?.let { add(row("", "Без категории", it)) }
        }
    }

    /** Сколько материалов в каждом разделе. */
    fun totals(archives: List<Archive>, chatId: Long? = null, category: String? = null): Map<Section, Int> {
        val counts = IntArray(Section.entries.size)
        for (archive in archives) {
            if (chatId != null && archive.chatId != chatId) continue
            for (held in archive.items.values) {
                if (category != null && archive.categoryOf(held.card) != category) continue
                counts[Section.ALL.ordinal]++
                counts[held.card.section.ordinal]++
            }
        }
        return Section.entries.associateWith { counts[it.ordinal] }
    }
}

/** Сколько видео в группе или категории лежит открытыми и скольким ещё не доверяют. */
class TrustCount(val opened: Int, val fresh: Int) {
    companion object {
        fun of(archive: Archive, category: String?, trusted: Map<String, *>): TrustCount {
            val videos = archive.items.values.filter { it.card.type == ItemType.VIDEO && (category == null || archive.categoryOf(it.card) == category) }
            val opened = videos.count { it.card.id in trusted }
            return TrustCount(opened, videos.size - opened)
        }
    }
}
