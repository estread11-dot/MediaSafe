package com.mediasafe.app.work

import com.mediasafe.app.storage.DeviceCipher
import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.storage.SafeFile
import com.mediasafe.app.storage.VaultSilentException
import com.mediasafe.app.vault.DocName
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** Один файл отправки. */
@Serializable
data class ShipmentFile(
    val name: String,
    val size: Long,

    /** Его уже пробовали отправить. Прежде чем повторить, надо посмотреть, не дошёл ли он. */
    val tried: Boolean = false,

    /** Номер сообщения в группе. Ноль, пока Telegram не подтвердил. */
    val messageId: Long = 0,
)

/** Отправка: части оригинала и карточка или одна карточка, если её просто исправили. */
@Serializable
data class Shipment(
    val id: String,
    val chatId: Long,

    /** По часам Telegram, миллисекунды с 1970 года. */
    val created: Long,
    val files: List<ShipmentFile>,

    /** Номер материала или категории, к которым это относится. Сама карточка зашифрована, и иначе этого не узнать. */
    val about: String = "",
) {
    val size: Long get() = files.sumOf { it.size }
    val sent: Long get() = files.filter { it.messageId != 0L }.sumOf { it.size }
}

/**
 * Очередь отправки на диске. В ней лежит только шифротекст, поэтому загрузка идёт и при запертом архиве,
 * а после перезапуска продолжается сама.
 */
class Outbox(private val folder: File, private val cipher: DeviceCipher) {
    /** Записи, которые не прочитались: защищённое хранилище телефона не ответило. */
    private var unread = false
    private val removed = CopyOnWriteArrayList<(String) -> Unit>()
    private val moved = CopyOnWriteArrayList<(String) -> Unit>()
    private val _state = MutableStateFlow(load())

    /** Отправки от старых к новым. */
    val state: StateFlow<List<Shipment>> = _state.asStateFlow()

    val items: List<Shipment> get() = _state.value

    /** Отправку убрали: она закончена или больше не нужна. */
    fun onRemoved(listener: (String) -> Unit) {
        removed += listener
    }

    /** Отправка сейчас поменяет группу. То, что уходит в прежнюю, надо остановить. */
    fun onMoved(listener: (String) -> Unit) {
        moved += listener
    }

    /** Читает то, что не прочиталось при запуске. */
    @Synchronized
    fun reread() {
        if (!unread) return
        unread = false
        val known = _state.value.map { it.id }.toSet()
        val fresh = folder.listFiles().orEmpty().filter { !it.name.endsWith(UNFINISHED) && it.name !in known }.mapNotNull(::read)
        if (fresh.isNotEmpty()) _state.value = (_state.value + fresh).sortedBy { it.created }
    }

    /** Папка для новой отправки. Пока её не приняли, для очереди её нет. */
    fun draft(id: String): File = File(folder, id + UNFINISHED).apply { mkdirs() }

    /**
     * Принимает собранную отправку вместе с её папкой. Папка переезжает в очередь целиком, одним движением:
     * оборваться посередине это не может.
     * @return группа, в которую она пойдёт: пока файл шифровался, архив мог переехать.
     */
    @Synchronized
    fun accept(sealed: Shipment, place: File = File(folder, sealed.id + UNFINISHED)): Long {
        val shipment = sealed.copy(chatId = homes[sealed.chatId] ?: sealed.chatId)
        folder.mkdirs()
        write(place, shipment)
        if (!place.renameTo(File(folder, shipment.id))) {
            File(place, JOB).delete()
            throw IOException("rename failed")
        }
        _state.value += shipment
        return shipment.chatId
    }

    /** Отказаться от несобранной отправки. */
    fun abandon(id: String) {
        File(folder, id + UNFINISHED).deleteRecursively()
    }

    /** Ложь, если этой отправки в очереди уже нет: материал удалили или архив переехал в другую группу. */
    fun update(shipment: Shipment): Boolean = update(shipment, shipment.chatId)

    @Synchronized
    private fun update(shipment: Shipment, from: Long): Boolean {
        if (_state.value.none { it.id == shipment.id && it.chatId == from }) return false
        write(File(folder, shipment.id), shipment)
        _state.value = _state.value.map { if (it.id == shipment.id) shipment else it }
        return true
    }

    /** Убирает отправку и возвращает её последнее состояние. Null, если её уже нет. */
    fun remove(id: String): Shipment? {
        val last = synchronized(this) {
            _state.value.firstOrNull { it.id == id }.also { _state.value = _state.value.filter { it.id != id } }
        }
        removed.forEach { it(id) }
        File(folder, id).deleteRecursively()
        return last
    }

    /** Куда переехали архивы, пока приложение работает. Файл мог начать шифроваться ещё для прежней группы. */
    private val homes = HashMap<Long, Long>()

    /** Архив переехал в другую группу: всё, что ещё не ушло, пойдёт в неё с самого начала. */
    fun move(from: Long, to: Long) {
        synchronized(this) { homes[from] = to }
        for (shipment in items.filter { it.chatId == from }) {
            moved.forEach { it(shipment.id) }
            update(shipment.copy(chatId = to, files = shipment.files.map { it.copy(tried = false, messageId = 0) }), from)
        }
    }

    fun fileOf(shipment: Shipment, file: ShipmentFile) = File(File(folder, shipment.id), file.name)

    /** Где лежит ещё не отправленный файл. Null, если его в очереди нет. */
    fun find(name: DocName): File? {
        val wanted = name.toString()
        for (shipment in items) shipment.files.firstOrNull { it.name == wanted }?.let { file -> return fileOf(shipment, file).takeIf { it.exists() } }
        return null
    }

    private fun load(): List<Shipment> = folder.listFiles().orEmpty().mapNotNull { place ->
        if (place.name.endsWith(UNFINISHED)) {
            // Упаковка оборвалась на полпути.
            place.deleteRecursively()
            null
        } else {
            read(place)
        }
    }.sortedBy { it.created }

    private fun write(place: File, shipment: Shipment) = SafeFile.write(File(place, JOB), cipher.protect(Json.encodeToString(shipment).toByteArray()))

    private fun read(place: File): Shipment? = try {
        SafeFile.read(File(place, JOB))?.let(cipher::unprotect)?.let { Json.decodeFromString<Shipment>(String(it)) }
    } catch (e: VaultSilentException) {
        ErrorLog.write("Очередь", e)
        unread = true
        null
    } catch (e: IllegalArgumentException) {
        ErrorLog.write("Очередь", e)
        null
    }

    private companion object {
        const val JOB = "job.bin"
        const val UNFINISHED = ".new"
    }
}
