package com.mediasafe.app.work

import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.telegram.Account
import com.mediasafe.app.telegram.Depot
import com.mediasafe.app.telegram.Refusal
import com.mediasafe.app.telegram.SendResult
import com.mediasafe.app.telegram.SignIn
import com.mediasafe.app.telegram.StoredFile
import com.mediasafe.app.telegram.TdError
import com.mediasafe.app.vault.DocName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** Что показать об отправке прямо сейчас. */
data class UploadView(
    val phase: Phase = Phase.STARTING,

    /** Отправка, которая сейчас в работе. */
    val current: String = "",

    /** Сколько байт из неё уже на сервере. */
    val done: Long = 0,
    val busyUntil: Instant = Instant.EPOCH,
) {
    enum class Phase {
        STARTING,

        /** Нужен вход в Telegram. */
        SIGNED_OUT,
        OFFLINE,

        /** Telegram попросил подождать. */
        BUSY,
        WORKING,

        /** Всё, что можно, отправлено. */
        IDLE,

        /** Не получается записать на диск. */
        BROKEN,
    }
}

/**
 * Отправляет очередь в Telegram. Работает и при запертом архиве: ключи ему не нужны.
 *
 * Каждый файл сначала помечается на диске, потом отправляется, а из очереди уходит, только когда Telegram
 * подтвердил все части. После обрыва приложение ищет файл в группе по случайному имени и лишь потом повторяет.
 */
class Uploader(private val outbox: Outbox, private val account: Account, private val depot: Depot, private val cache: Cache, private val now: () -> Instant = Instant::now) {
    private class Trouble(val until: Instant, val refusal: Refusal)

    private val bell = Channel<Unit>(Channel.CONFLATED)

    /** Что отправляется прямо сейчас и нужно ли ещё. */
    @Volatile
    private var flight: Pair<String, MutableStateFlow<Boolean>>? = null
    private val _view = MutableStateFlow(UploadView())
    private val _refused = MutableStateFlow<Map<String, Refusal>>(emptyMap())
    private val posted = CopyOnWriteArrayList<(Long, StoredFile) -> Unit>()
    private val blocked = HashMap<String, Trouble>()
    private var busyUntil = Instant.EPOCH

    init {
        // Материал удалили, пока он уходил. Досылать гигабайты, чтобы тут же их стереть, незачем.
        outbox.onRemoved(::drop)
        outbox.onMoved(::drop)
    }

    private fun drop(id: String) {
        flight?.takeIf { it.first == id }?.second?.value = false
    }

    val view: StateFlow<UploadView> = _view.asStateFlow()

    /** Отправки, которые Telegram не принял, и почему. */
    val refused: StateFlow<Map<String, Refusal>> = _refused.asStateFlow()

    /** Файл появился в группе. */
    fun onPosted(listener: (Long, StoredFile) -> Unit) {
        posted += listener
    }

    fun wake() {
        bell.trySend(Unit)
    }

    /** Попробовать снова то, что Telegram не принял. */
    fun retry() {
        synchronized(blocked) { blocked.clear() }
        _refused.value = emptyMap()
        wake()
    }

    suspend fun run() {
        while (true) {
            var pause = 1000L
            try {
                if (step()) continue
            } catch (e: CancellationException) {
                throw e
            } catch (e: TdError) {
                if (!Refusal.isConnection(e)) ErrorLog.write("Отправка", e)
                pause = NETWORK_PAUSE
            } catch (e: Exception) {
                // Чаще всего это память телефона. Очередь не должна из-за неё встать навсегда: место уступает кеш.
                ErrorLog.write("Отправка", e)
                if (e is IOException) cache.shrink(DISK_SLACK)
                _view.value = UploadView(UploadView.Phase.BROKEN)
                pause = NETWORK_PAUSE
            }
            withTimeoutOrNull(pause) { bell.receive() }
        }
    }

    /** Делает одно дело. Ложь — делать пока нечего. */
    private suspend fun step(): Boolean {
        val moment = now()
        val state = account.state.value
        if (state !is SignIn.Ready) return show(if (state is SignIn.Loading) UploadView.Phase.STARTING else UploadView.Phase.SIGNED_OUT)
        outbox.reread()
        val ready = synchronized(blocked) { outbox.items.filter { item -> blocked[item.id]?.let { it.until <= moment } ?: true } }
        if (ready.isEmpty()) return show(UploadView.Phase.IDLE)
        if (!account.online.value) return show(UploadView.Phase.OFFLINE)
        if (busyUntil > moment) return false.also { _view.value = UploadView(UploadView.Phase.BUSY, busyUntil = busyUntil) }
        // Правка названия или комментария не должна ждать, пока уйдёт большое видео.
        deliver(ready.firstOrNull { it.size <= SMALL } ?: ready.first())
        return true
    }

    private fun show(phase: UploadView.Phase): Boolean {
        _view.value = UploadView(phase)
        return false
    }

    private suspend fun deliver(first: Shipment) {
        var shipment = first
        for (i in shipment.files.indices) {
            var file = shipment.files[i]
            if (file.messageId != 0L) continue
            val sent = shipment.sent
            fun progress(done: Long) {
                _view.value = UploadView(UploadView.Phase.WORKING, shipment.id, sent + done)
            }
            progress(0)
            val found = if (file.tried) depot.find(shipment.chatId, DocName.parse(file.name)!!, Instant.ofEpochMilli(shipment.created)) else null
            val message = if (found != null) {
                if (found.size == file.size) found.messageId else 0
            } else {
                if (!file.tried) {
                    file = file.copy(tried = true)
                    shipment = shipment.replacing(i, file)
                    if (!outbox.update(shipment)) return
                }
                when (val answer = send(shipment, file, ::progress)) {
                    SendResult.Dropped -> return
                    is SendResult.Sent -> if (answer.storedSize == file.size) answer.messageId else 0
                    is SendResult.Refused -> return handle(answer.refusal, shipment)
                    // Что стало с файлом, покажет группа, когда связь восстановится.
                    SendResult.Unknown -> {
                        withTimeoutOrNull(1000) { bell.receive() }
                        return
                    }
                }
            }
            if (message == 0L) return handle(Refusal(Refusal.Reason.REJECTED, "Telegram сохранил файл не целиком"), shipment)
            shipment = shipment.replacing(i, file.copy(messageId = message))
            if (outbox.update(shipment)) continue
            // Пока файл уходил, пользователь удалил материал. В группе от него ничего не должно остаться.
            depot.delete(shipment.chatId, listOf(message))
            return
        }
        finish(shipment)
    }

    private suspend fun send(shipment: Shipment, file: ShipmentFile, progress: (Long) -> Unit): SendResult {
        val wanted = MutableStateFlow(true)
        flight = shipment.id to wanted
        try {
            // Удалить могли и за миг до этого.
            if (outbox.items.none { it.id == shipment.id && it.chatId == shipment.chatId }) return SendResult.Dropped
            return depot.send(shipment.chatId, outbox.fileOf(shipment, file), wanted, progress)
        } finally {
            flight = null
        }
    }

    private fun Shipment.replacing(at: Int, file: ShipmentFile) = copy(files = files.mapIndexed { i, known -> if (i == at) file else known })

    private fun finish(shipment: Shipment) {
        for (file in shipment.files) {
            val name = DocName.parse(file.name)!!
            posted.forEach { it(shipment.chatId, StoredFile(name, file.messageId, file.size, now())) }
            // Отправленное сразу остаётся в кеше: это тот же самый шифротекст, скачивать его незачем.
            outbox.fileOf(shipment, file).takeIf { it.exists() }?.let { cache.adopt(name, it) }
        }
        outbox.remove(shipment.id)
        synchronized(blocked) { blocked.remove(shipment.id) }
        _refused.value -= shipment.id
    }

    private fun handle(refusal: Refusal, shipment: Shipment) {
        val moment = now()
        when (refusal.reason) {
            Refusal.Reason.NETWORK -> busyUntil = moment.plusMillis(NETWORK_PAUSE)
            Refusal.Reason.BUSY -> busyUntil = moment.plusMillis(if (refusal.retryAfterSeconds > 0) (refusal.retryAfterSeconds * 1000).toLong() else 60_000)
            Refusal.Reason.SIGNED_OUT -> Unit
            else -> {
                synchronized(blocked) { blocked[shipment.id] = Trouble(moment.plusSeconds(BLOCKED_SECONDS), refusal) }
                _refused.value += shipment.id to refusal
            }
        }
    }

    private companion object {
        const val SMALL = 1L shl 20
        const val NETWORK_PAUSE = 15_000L
        const val BLOCKED_SECONDS = 600L

        /** Очереди надо записывать, что уже ушло, даже если память телефона полна. */
        const val DISK_SLACK = 16L shl 20
    }
}
