package com.mediasafe.app.work

import com.mediasafe.app.telegram.Account
import com.mediasafe.app.telegram.Depot
import com.mediasafe.app.telegram.SignIn
import com.mediasafe.app.telegram.StoredFile
import com.mediasafe.app.telegram.TdError
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.Catalog
import com.mediasafe.app.vault.DocName
import com.mediasafe.app.vault.ItemCard
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Точно такой же материал, который в архиве уже есть.
 *
 * @param id его номер.
 * @param sure проверено, что он и правда лежит в Telegram или стоит в очереди. Без связи этого не узнать.
 */
data class Twin(val id: String, val sure: Boolean)

/**
 * По чему узнаются повторы, пока архив заперт: отпечатки, случайные номера и имена файлов. Названий и
 * комментариев здесь нет.
 */
class Prints(archives: List<Archive>) {
    private val known = ConcurrentHashMap<Pair<Long, String>, List<Pair<String, Int>>>()
    private val files = archives.associate { it.chatId to it.files }

    init {
        for (archive in archives) archive.items.values.forEach { add(archive.chatId, it.card) }
    }

    fun add(chatId: Long, item: ItemCard) {
        known.merge(chatId to item.print, listOf(item.id to item.parts)) { before, fresh -> before + fresh }
    }

    fun of(chatId: Long, print: String): List<Pair<String, Int>> = known[chatId to print].orEmpty()
    fun messageOf(chatId: Long, file: String): Long = files[chatId]?.get(file) ?: 0
}

/**
 * Ищет повторы. Каталог может отставать от группы: материал удалили на другом устройстве, а здесь об этом ещё
 * не знают. Сказать «такой уже есть» можно, только посмотрев в саму группу: после этих слов человек сотрёт
 * исходный файл.
 */
class Twins(private val catalog: Catalog, private val outbox: Outbox, private val account: Account, private val depot: Depot) {
    /** Что отправило само приложение с тех пор, как его запустили. Запертый каталог этого не видит. */
    private val posted = ConcurrentHashMap<String, Long>()

    fun note(file: StoredFile) {
        posted[file.name.toString()] = file.messageId
    }

    /** Запоминает всё нужное для поиска. Во время работы архив могут запереть. */
    fun remember() = Prints(catalog.all)

    suspend fun find(chatId: Long, print: String, prints: Prints): Twin? {
        val fresh = catalog.find(chatId)?.items?.values?.filter { it.card.print == print }?.map { it.card.id to it.card.parts }.orEmpty()
        var unsure: Twin? = null
        for ((id, parts) in (fresh + prints.of(chatId, print)).distinct()) when (isWhole(chatId, id, parts, prints)) {
            true -> return Twin(id, sure = true)
            null -> unsure = unsure ?: Twin(id, sure = false)
            false -> Unit
        }
        return unsure
    }

    /** Все ли части материала на месте. Null, если сейчас этого не узнать. */
    private suspend fun isWhole(chatId: Long, id: String, parts: Int, prints: Prints): Boolean? {
        val archive = catalog.find(chatId)
        val queued = outbox.items.filter { it.chatId == chatId }.flatMapTo(HashSet()) { shipment -> shipment.files.map { it.name } }
        val messages = (0 until parts).map { DocName.data(id, it).toString() }.filter { it !in queued }.map { name ->
            val message = archive?.files?.get(name) ?: prints.messageOf(chatId, name).takeIf { it != 0L } ?: posted[name]
            // В запертом архиве не видно, что ушло в группу за последние минуты.
            message ?: return if (archive?.isComplete == true) false else null
        }
        if (messages.isEmpty()) return true
        if (account.state.value !is SignIn.Ready || !account.online.value) return null
        return try {
            withTimeoutOrNull(PATIENCE_MILLIS) { depot.has(chatId, messages) }
        } catch (_: TdError) {
            null
        }
    }

    private companion object {
        const val PATIENCE_MILLIS = 30_000L
    }
}
