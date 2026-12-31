package com.mediasafe.app.ui

import com.mediasafe.app.R
import com.mediasafe.app.storage.Section
import com.mediasafe.app.storage.SortBy
import com.mediasafe.app.vault.Address
import com.mediasafe.app.vault.Addresses
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.Held
import com.mediasafe.app.vault.ItemCard
import com.mediasafe.app.vault.ItemType
import java.time.LocalDate
import java.time.ZoneId

/** Материал на экране. */
data class Tile(val chatId: Long, val held: Held<ItemCard>, val category: String) {
    val item: ItemCard get() = held.card
    val key: String get() = "$chatId/${item.id}"

    /** Название в ленте. У песни расширение ни к чему. */
    val title: String get() = item.comment.ifEmpty { if (item.type == ItemType.AUDIO) item.name.substringBeforeLast('.') else item.name }.replace('\n', ' ')

    /** Как материал выглядит в списке чатов, когда он последний. */
    val preview: String get() = if (item.comment.isNotEmpty()) caption else when (item.type) {
        ItemType.PHOTO -> "Фотография"
        ItemType.VIDEO -> "Видео"
        else -> title
    }

    /** Комментарий говорит больше, чем имя файла. */
    val caption: String get() = item.comment.ifEmpty { item.name }.replace('\n', ' ')
}

/** Вкладка в сведениях, как в профиле Telegram. */
enum class InfoTab(val title: String) { MEDIA("Медиа"), FILES("Файлы"), LINKS("Ссылки"), MUSIC("Музыка"), NOTES("Сообщения") }

/** Ссылка из сообщения или подписи. */
data class LinkRow(val tile: Tile, val address: Address, val number: Int) {
    val key get() = "${tile.key}#$number"

    /** Что написано рядом со ссылкой. Пусто, если кроме неё ничего нет. */
    val around get() = tile.item.comment.trim().takeIf { it.length > address.url.length }?.replace('\n', ' ').orEmpty()
}

/** Что лежит во вкладках сведений о группе или категории. */
class Contents(private val tiles: Map<InfoTab, List<Tile>>, val links: List<LinkRow>) {
    fun of(tab: InfoTab): List<Tile> = tiles[tab].orEmpty()
    fun count(tab: InfoTab): Int = if (tab == InfoTab.LINKS) links.size else of(tab).size

    /** Вкладки, в которых что-то есть. */
    val tabs = InfoTab.entries.filter { count(it) > 0 }

    /** «196 фотографий, 6 видео»: стоит под названием, пока открыта вкладка. */
    fun words(tab: InfoTab): String = when (tab) {
        InfoTab.MEDIA -> of(tab).count { it.item.type == ItemType.VIDEO }.let { videos ->
            listOfNotNull(Words.photos(count(tab) - videos).takeIf { count(tab) > videos }, Words.videos(videos).takeIf { videos > 0 }).joinToString(", ")
        }
        InfoTab.FILES -> Words.files(count(tab))
        InfoTab.LINKS -> Words.links(count(tab))
        InfoTab.MUSIC -> Words.songs(count(tab))
        InfoTab.NOTES -> Words.notes(count(tab))
    }

    companion object {
        /** @param category номер категории, пустая строка — без категории, null — вся группа. */
        fun of(archive: Archive, category: String?, sort: SortBy, backwards: Boolean): Contents {
            val order: Comparator<Tile> = when (sort) {
                SortBy.DATE -> compareByDescending { it.item.created.toInstant() }
                SortBy.NAME -> Comparator { a, b -> Shelves.naturally(a.title, b.title) }
                SortBy.SIZE -> compareByDescending { it.item.size }
            }
            val all = Shelves.find(listOf(archive), archive.chatId, category, "").sortedWith(order.thenBy { it.item.id }).let { if (backwards) it.reversed() else it }
            val links = all.flatMap { tile -> Addresses.find(tile.item.comment).mapIndexed { i, address -> LinkRow(tile, address, i) } }
            return Contents(all.groupBy { it.item.section.tab }, links)
        }
    }
}

private val Section.tab get() = when (this) {
    Section.PHOTOS, Section.VIDEOS -> InfoTab.MEDIA
    Section.MUSIC -> InfoTab.MUSIC
    Section.NOTES -> InfoTab.NOTES
    Section.FILES, Section.ALL -> InfoTab.FILES
}

val ItemType.icon get() = when (this) {
    ItemType.PHOTO -> R.drawable.ic_photo
    ItemType.VIDEO -> R.drawable.ic_video
    ItemType.AUDIO -> R.drawable.ic_audio
    ItemType.FILE -> R.drawable.ic_file
}

val ItemCard.kind get() = when (type) {
    ItemType.PHOTO -> "Фото"
    ItemType.VIDEO -> "Видео"
    ItemType.AUDIO -> "Звук"
    ItemType.FILE -> if (isNote) "Сообщение" else "Файл"
}

val ItemCard.icon get() = if (isNote) R.drawable.ic_note else type.icon

val ItemCard.section get() = when (type) {
    ItemType.PHOTO -> Section.PHOTOS
    ItemType.VIDEO -> Section.VIDEOS
    ItemType.AUDIO -> Section.MUSIC
    ItemType.FILE -> if (isNote) Section.NOTES else Section.FILES
}

object Shelves {
    /**
     * Материалы одного архива или, если что-то ищут, всех сразу.
     *
     * @param category номер категории, пустая строка — без категории, null — все.
     */
    fun find(archives: List<Archive>, chatId: Long?, category: String?, search: String, section: Section = Section.ALL, today: LocalDate = LocalDate.now()): List<Tile> {
        // «2 января 2027» ищется как день, а не как три слова: двойка есть и в самом 2027.
        val named = Words.parseDay(search, today)
        val words = Words.plain(search).split(' ').filter { it.isNotEmpty() }
        fun isFrom(tile: Tile) = named != null && listOf(tile.added.toLocalDate(), tile.item.created.atZoneSameInstant(ZoneId.systemDefault()).toLocalDate()).any { day ->
            if (named.anyYear) day.month == named.day.month && day.dayOfMonth == named.day.dayOfMonth else day == named.day
        }
        return archives.filter { chatId == null || it.chatId == chatId }.flatMap { archive ->
            archive.items.values.mapNotNull { held ->
                if (section != Section.ALL && held.card.section != section) return@mapNotNull null
                val place = archive.categoryOf(held.card)
                if (category != null && place != category) return@mapNotNull null
                val name = archive.categories[place]?.card?.name.orEmpty()
                val tile = Tile(archive.chatId, held, name)
                val own = "${held.card.name}\n${held.card.comment}\n$name"
                val fits = when {
                    words.isEmpty() -> true
                    // Сами даты здесь не годятся: «12 января» заканчивается так же, как «2 января».
                    named != null -> isFrom(tile) || words.joinToString(" ") in Words.plain(own)
                    else -> Words.plain("$own\n${held.card.kind}\n${Words.spoken(held.card.created, today)}\n${Words.spoken(held.card.addedAt, today)}").let { text -> words.all { it in text } }
                }
                if (fits) tile else null
            }
        }
    }

    /** «Лиса 9» раньше «Лиса 10»: числа сравниваются как числа. */
    fun naturally(first: String, second: String): Int {
        val a = parts(first)
        val b = parts(second)
        for (i in 0 until minOf(a.size, b.size)) {
            val (left, right) = a[i] to b[i]
            val order = if (left[0].isDigit() && right[0].isDigit()) left.toBigInteger().compareTo(right.toBigInteger()) else left.compareTo(right)
            if (order != 0) return order
        }
        return a.size - b.size
    }

    private val chunk = Regex("\\d+|\\D+")
    private fun parts(text: String) = chunk.findAll(Words.plain(text)).map { it.value }.toList()
}
