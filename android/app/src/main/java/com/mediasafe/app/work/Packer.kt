package com.mediasafe.app.work

import com.mediasafe.app.crypto.ArchiveKey
import com.mediasafe.app.crypto.KeyPurpose
import com.mediasafe.app.crypto.Sealed
import com.mediasafe.app.storage.ArchiveLock
import com.mediasafe.app.storage.SafeFile
import com.mediasafe.app.vault.Card
import com.mediasafe.app.vault.CardFile
import com.mediasafe.app.vault.Catalog
import com.mediasafe.app.vault.CategoryCard
import com.mediasafe.app.vault.DocName
import com.mediasafe.app.vault.ItemCard
import com.mediasafe.app.vault.ItemType
import com.mediasafe.app.vault.ReserveCard
import com.mediasafe.app.vault.here
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.time.OffsetDateTime
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Открытое содержимое, которое надо зашифровать. Оно только читается. */
interface Source {
    val name: String

    /** Размер, который сообщает система. Может оказаться неточным или неизвестным, тогда он отрицательный. */
    val size: Long

    /** Когда файл изменяли в последний раз. У скриншотов и картинок из переписки другой даты не бывает. */
    val modified: OffsetDateTime? get() = null
    fun open(): InputStream
}

/** Что удалось узнать о содержимом до шифрования. */
class Facts(
    val type: ItemType = ItemType.FILE,
    val mime: String = "application/octet-stream",
    val width: Int = 0,
    val height: Int = 0,
    val seconds: Double = 0.0,

    /** Когда снято, если это записано в самом файле. */
    val taken: OffsetDateTime? = null,

    /** Миниатюра JPEG. Пустая, если показать нечего. */
    val thumb: ByteArray = ByteArray(0),
)

/** Что пользователь указал перед отправкой. */
data class Draft(val name: String, val category: String = "", val comment: String = "", val created: OffsetDateTime? = null)

sealed interface PackResult {
    data class Packed(val item: ItemCard) : PackResult

    /** Точно такой же материал в этом архиве уже есть. */
    data class Duplicate(val twin: Twin) : PackResult
}

/** В телефоне нет места под шифротекст. */
class NoRoomException : IOException("ENOSPC")

/** Зашифрованный оригинал, который ещё никуда не отправлен. */
class SealedItem(val item: ItemCard, val thumb: ByteArray)

/**
 * Шифрует файлы и правки и ставит их в очередь. На память телефона пишется уже шифротекст, открытых копий и
 * временных файлов не бывает.
 */
class Packer(
    private val lock: ArchiveLock,
    private val outbox: Outbox,
    private val catalog: Catalog,
    private val cache: Cache,
    private val twins: Twins,
    private val serverNow: () -> Instant,
    private val partSize: Long = ItemCard.PART_SIZE,
) {
    /** Сколько места в памяти телефона, где лежит эта папка. Подменяется только в тестах. */
    @Volatile
    var freeSpace: (File) -> Long = { if (it.exists()) it.usableSpace else Long.MAX_VALUE }

    /** Шифрует содержимое в эту папку. Прервать можно в любую минуту, тогда папку надо стереть. */
    suspend fun seal(key: ArchiveKey, source: Source, facts: Facts, place: File, id: String = DocName.newId(), progress: (Long) -> Unit): SealedItem {
        var expected = maxOf(0, source.size)
        var before: Pair<Long, String>? = null
        repeat(ATTEMPTS) {
            room(place, expected)
            // Сколько будет частей, надо знать заранее: это записано в каждой из них. Если система
            // ошиблась в размере и частей вышло другое число, начинаем заново.
            val parts = parts(expected)
            val read = write(key, source, place, id, parts, progress)
            val (size, print) = read
            // Файл вышел короче, чем обещала система. Либо она ошиблась, либо облачное хранилище молча оборвало
            // чтение, и тогда в архив попал бы обрывок. Обрыв дважды в одном и том же месте не случается.
            val isWhole = size >= source.size || read == before
            if (isWhole && parts(size) == parts) return SealedItem(
                ItemCard(
                    id = id, at = serverNow().here(), added = serverNow().here(), name = source.name, type = facts.type, mime = facts.mime, size = size, parts = parts, part = partSize,
                    created = facts.taken ?: source.modified ?: serverNow().here(), width = facts.width, height = facts.height, seconds = facts.seconds, print = print, thumb = facts.thumb.size,
                ),
                facts.thumb,
            )
            for (part in 0..parts) File(place, DocName.data(id, part).toString()).delete()
            before = read
            expected = size
        }
        throw IOException("cut")
    }

    private fun parts(size: Long) = maxOf(1, (size + partSize - 1) / partSize).toInt()

    private suspend fun write(key: ArchiveKey, source: Source, place: File, id: String, parts: Int, progress: (Long) -> Unit): Pair<Long, String> {
        val content = key.of(KeyPurpose.CONTENT)
        val fingerprint = key.of(KeyPurpose.FINGERPRINT)
        val print = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(fingerprint, "HmacSHA256")) }
        val buffer = ByteArray(PORTION)
        try {
            var total = 0L
            source.open().use { input ->
                var ended = false
                for (part in 0 until parts) {
                    val name = DocName.data(id, part)
                    FileOutputStream(File(place, name.toString())).use { file ->
                        // Поток закончен, только когда закрыт, а файл должен дойти до памяти телефона раньше.
                        val sealer = Sealed.sealer(Unclosed(file), content, name.bound(parts))
                        var left = partSize
                        while (left > 0 && !ended) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                            if (read < 0) {
                                ended = true
                                break
                            }
                            print.update(buffer, 0, read)
                            sealer.write(buffer, 0, read)
                            left -= read
                            total += read
                            progress(total)
                        }
                        sealer.close()
                        file.fd.sync()
                    }
                }
                // Файл оказался длиннее, чем обещала система: дочитываем, чтобы узнать настоящий размер.
                while (!ended) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) ended = true else total += read
                }
            }
            return total to print.doFinal().joinToString("") { "%02x".format(it) }
        } finally {
            content.fill(0)
            fingerprint.fill(0)
            buffer.fill(0)
        }
    }

    /**
     * Ставит зашифрованный материал в очередь вместе с его карточкой.
     *
     * @param place папка с частями. Карточка сначала пишется в неё же, а потом вся папка одним движением
     * переезжает в очередь. Приложение могут закрыть в любую секунду, и материал всегда либо здесь, либо там.
     */
    fun post(key: ArchiveKey, chatId: Long, sealed: SealedItem, draft: Draft, place: File): ItemCard {
        val card = DocName.card(DocName.newId())
        val now = serverNow()
        val item = sealed.item.copy(at = now.here(), added = now.here(), name = draft.name, category = draft.category, comment = draft.comment, created = draft.created ?: sealed.item.created)
        val parts = (0 until item.parts).map { part ->
            val name = DocName.data(item.id, part).toString()
            ShipmentFile(name, File(place, name).length().also { if (it == 0L) throw IOException("lost") })
        }
        val written = write(place, card, item, sealed.thumb, key)
        val home = try {
            outbox.accept(Shipment(card.id, chatId, now.toEpochMilli(), parts + written, about = item.id), place)
        } catch (e: IOException) {
            File(place, card.toString()).delete()
            throw e
        }
        catalog.change(home) { it.with(item, card.toString()) }
        return item
    }

    /**
     * Шифрует и сразу ставит в очередь.
     *
     * @param prints по чему узнавать повторы: архив могут запереть, пока файл шифруется.
     */
    suspend fun pack(key: ArchiveKey, chatId: Long, source: Source, facts: Facts, draft: Draft, prints: Prints, progress: (Long) -> Unit = {}): PackResult {
        // Папка в той же памяти, что и очередь: потом она просто сменит имя.
        val place = outbox.draft(DocName.newId())
        try {
            val sealed = seal(key, source, facts, place, progress = progress)
            twins.find(chatId, sealed.item.print, prints)?.let { return PackResult.Duplicate(it) }
            return PackResult.Packed(post(key, chatId, sealed, draft, place).also { prints.add(chatId, it) })
        } finally {
            place.deleteRecursively()
        }
    }

    /** Текстовое сообщение. Текст лежит и внутри файла, и в карточке, а показывается тот, что в карточке: после правки он новее. */
    fun write(chatId: Long, category: String, text: String): ItemCard {
        val key = checkNotNull(lock.lease()) { "Архив заперт" }
        val (content, fingerprint) = key.of(KeyPurpose.CONTENT) to key.of(KeyPurpose.FINGERPRINT)
        val data = text.toByteArray()
        val card = DocName.card(DocName.newId())
        val place = outbox.draft(card.id)
        try {
            room(place, data.size.toLong())
            val name = DocName.data(DocName.newId(), 0)
            val closed = Sealed.seal(data, content, name.bound(1))
            SafeFile.write(File(place, name.toString()), closed)
            val now = serverNow()
            val item = ItemCard(
                id = name.id, at = now.here(), added = now.here(), created = now.here(), name = ItemCard.NOTE_NAME, mime = ItemCard.NOTE_MIME, size = data.size.toLong(), part = partSize,
                category = category, comment = text, print = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(fingerprint, "HmacSHA256")) }.doFinal(data).joinToString("") { "%02x".format(it) },
            )
            val files = listOf(ShipmentFile(name.toString(), closed.size.toLong()), write(place, card, item, ByteArray(0), key))
            val home = outbox.accept(Shipment(card.id, chatId, now.toEpochMilli(), files, about = item.id), place)
            catalog.change(home) { it.with(item, card.toString()) }
            return item
        } catch (e: IOException) {
            outbox.abandon(card.id)
            throw e
        } finally {
            key.erase()
            content.fill(0)
            fingerprint.fill(0)
            data.fill(0)
        }
    }

    /** Отправляет исправленную карточку: новое название, категорию или комментарий. Номер правки приложение увеличит само. */
    fun send(chatId: Long, card: Card, thumb: ByteArray = ByteArray(0)) {
        val key = checkNotNull(lock.lease()) { "Архив заперт" }
        try {
            val name = DocName.card(DocName.newId())
            val now = serverNow()
            val known = catalog.find(chatId)
            val next = when (card) {
                // День добавления от правки меняться не должен, даже если прежняя карточка его не хранила.
                // Каталог мог забыть карточку, а в группе лежит её прежняя правка: новая всё равно должна быть старше.
                is ItemCard -> card.copy(rev = maxOf((known?.items?.get(card.id)?.card?.rev ?: 0) + 1, card.rev), at = now.here(), added = card.addedAt, thumb = thumb.size)
                is CategoryCard -> card.copy(rev = maxOf((known?.categories?.get(card.id)?.card?.rev ?: 0) + 1, card.rev), at = now.here(), thumb = thumb.size)
                is ReserveCard -> card.copy(rev = maxOf((known?.reserve?.card?.rev ?: 0) + 1, card.rev), at = now.here())
            }
            val place = outbox.draft(name.id)
            val home = outbox.accept(Shipment(name.id, chatId, now.toEpochMilli(), listOf(write(place, name, next, thumb, key)), about = next.id))
            catalog.change(home) { it.with(next, name.toString()) }
        } finally {
            key.erase()
        }
    }

    /** Карточка сразу попадает и в кеш: по ней видна миниатюра, не дожидаясь отправки. */
    private fun write(place: File, name: DocName, card: Card, thumb: ByteArray, key: ArchiveKey): ShipmentFile {
        val data = CardFile.pack(card, thumb, name, key.of(KeyPurpose.CARD))
        SafeFile.write(File(place, name.toString()), data)
        cache.write(name, data)
        return ShipmentFile(name.toString(), data.size.toLong())
    }

    private fun room(place: File, size: Long) {
        val lacking = size + SPARE - freeSpace(place)
        if (lacking <= 0) return
        // Копии из Telegram можно скачать заново, а новый материал ждать не должен.
        cache.shrink(lacking)
        if (freeSpace(place) < size + SPARE) throw NoRoomException()
    }

    private class Unclosed(private val file: FileOutputStream) : java.io.FilterOutputStream(file) {
        override fun write(data: ByteArray, offset: Int, count: Int) = file.write(data, offset, count)
        override fun close() = Unit
    }

    private companion object {
        const val PORTION = 1 shl 18
        const val ATTEMPTS = 5
        const val SPARE = 48L shl 20
    }
}
