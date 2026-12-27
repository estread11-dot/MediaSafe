package com.mediasafe.app.work

import com.mediasafe.app.crypto.ArchiveKey
import com.mediasafe.app.storage.ArchiveLock
import com.mediasafe.app.storage.ErrorLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import java.time.OffsetDateTime

/**
 * Файл, который пользователь выбрал для архива.
 *
 * @param place по чему этот файл найдётся после перезапуска. Пустой — уже не найдётся.
 * @param leftover остался от прошлого запуска. Он мог успеть попасть в архив, и удивляться этому не надо.
 */
class ImportJob(val chatId: Long, val source: Source, val draft: Draft, val place: String = "", val leftover: Boolean = false)

/**
 * Что показать, пока файлы шифруются.
 *
 * @param waiting в телефоне нет места. Оно освободится, когда уйдёт то, что уже зашифровано.
 */
data class ImportView(val name: String, val number: Int, val total: Int, val fraction: Float, val waiting: Boolean = false)

/** Чем всё закончилось. */
class ImportSummary(val added: Int = 0, val known: List<Pair<ImportJob, Twin>> = emptyList(), val failed: List<Pair<ImportJob, Exception>> = emptyList()) {
    val isEmpty get() = added == 0 && known.isEmpty() && failed.isEmpty()

    /** Файлы, о которых человек обязан узнать: их в архиве нет или это не удалось проверить. */
    val unsettled: List<ImportJob> get() = failed.map { it.first } + known.filter { !it.second.sure }.map { it.first }
}

/**
 * Шифрует выбранные файлы один за другим. Ключ берёт в начале и держит до конца: если архив за это время
 * запрут, работа доделается, а копия ключа тут же сотрётся. Невыполненное переживает и перезапуск.
 */
class Importer(
    private val lock: ArchiveLock,
    private val packer: Packer,
    private val twins: Twins,
    private val outbox: Outbox,
    private val ledger: Ledger,
    private val probe: suspend (Source) -> Facts,
    private val scope: CoroutineScope,
) {
    private val queue = ArrayDeque<ImportJob>()
    private val writing = Any()
    private val _view = MutableStateFlow<ImportView?>(null)
    private val _report = MutableStateFlow<ImportSummary?>(null)
    private var summary = ImportSummary()
    private var current: ImportJob? = null

    /** Принятые файлы, которые на диске ещё числятся непринятыми. */
    private val settled = mutableListOf<ImportJob>()
    private var work: Job? = null
    private var number = 0
    private var total = 0
    private var rememberedAt = 0L

    /** Null, если шифровать нечего. */
    val view: StateFlow<ImportView?> = _view.asStateFlow()

    /** Итог, который человек ещё не видел. */
    val report: StateFlow<ImportSummary?> = _report.asStateFlow()

    /** Как по записи снова найти файл. Null, если его уже не достать. */
    var finder: (String) -> Source? = { null }

    /** Файл больше не нужен: можно вернуть системе разрешение на его чтение. */
    var forgotten: (String) -> Unit = {}

    /** Человек увидел итог. До этой минуты он переживает и блокировку, и перезапуск. */
    fun reportSeen() {
        val key = lock.lease() ?: return
        try {
            synchronized(this) {
                if (work != null) return
                settled += summary.failed.map { it.first } + summary.known.map { it.first }
                summary = ImportSummary()
                _report.value = null
            }
            remember(key)
        } finally {
            key.erase()
        }
    }

    /** Ложь, если архив заперт. */
    fun add(jobs: List<ImportJob>): Boolean {
        if (jobs.isEmpty()) return true
        val key = lock.lease() ?: return false
        try {
            val own = lock.lease() ?: return false
            synchronized(this) {
                queue += jobs
                if (work == null) {
                    number = 0
                    total = 0
                    _report.value = null
                    launchWork(own, twins.remember())
                } else {
                    own.erase()
                }
                total += jobs.size
                if (_view.value == null) _view.value = ImportView(jobs.first().draft.name, 1, total, 0f)
            }
            remember(key)
        } finally {
            key.erase()
        }
        return true
    }

    /** Архив переехал в другую группу: всё, до чего ещё не дошла очередь, пойдёт в неё. */
    fun move(from: Long, to: Long) {
        fun moved(job: ImportJob) = if (job.chatId == from) ImportJob(to, job.source, job.draft, job.place, job.leftover) else job
        synchronized(this) {
            val left = queue.map(::moved)
            queue.clear()
            queue += left
            // То, что шифруется прямо сейчас, перенаправит очередь отправки.
            current = current?.let(::moved)
            summary = ImportSummary(summary.added, summary.known.map { moved(it.first) to it.second }, summary.failed.map { moved(it.first) to it.second })
        }
        val key = lock.lease() ?: return
        try {
            remember(key)
        } finally {
            key.erase()
        }
    }

    /** Доделывает то, что не успело прежнее приложение: Android закрыл его или телефон перезагрузился. */
    fun resume() {
        // О своих делах приложение помнит само.
        if (synchronized(this) { work != null || !summary.isEmpty }) return
        val key = lock.lease() ?: return
        val left = try {
            ledger.read(key)
        } finally {
            key.erase()
        }
        add(
            left.map { entry ->
                ImportJob(
                    entry.chatId, finder(entry.place) ?: Lost(entry.name),
                    Draft(entry.name, entry.category, entry.comment, entry.created.takeIf { it.isNotEmpty() }?.let(OffsetDateTime::parse)), entry.place, leftover = true,
                )
            },
        )
    }

    /** Файл, до которого после перезапуска не добраться. О нём надо честно сказать. */
    private class Lost(override val name: String) : Source {
        override val size = -1L
        override fun open() = throw SecurityException()
    }

    /** Пользователь передумал. Уже зашифрованное отправится, остальное забудется. */
    fun cancel() {
        synchronized(this) {
            settled += listOfNotNull(current) + queue
            queue.clear()
            work
        }?.cancel()
    }

    private fun launchWork(key: ArchiveKey, prints: Prints) {
        work = scope.launch(Dispatchers.IO) {
            try {
                run(key, prints)
            } finally {
                finish(key, prints, scope.coroutineContext[Job]?.isActive != false)
            }
        }
    }

    /** @param alive ложь, если останавливается всё приложение: тогда запись на диске должна остаться прежней. */
    private fun finish(key: ArchiveKey, prints: Prints, alive: Boolean) {
        synchronized(this) { current = null }
        if (alive) remember(key)
        synchronized(this) {
            work = null
            // Пока список записывался, могли выбрать ещё что-нибудь.
            if (alive && queue.isNotEmpty()) return launchWork(key, prints)
            _view.value = null
            _report.value = summary.takeIf { !it.isEmpty }
        }
        key.erase()
    }

    @Synchronized
    private fun next(): ImportJob? = queue.removeFirstOrNull()?.also {
        current = it
        number++
    }

    private suspend fun run(key: ArchiveKey, prints: Prints) {
        while (true) {
            val job = next() ?: return
            fun show(done: Long, waiting: Boolean = false) {
                val share = if (job.source.size > 0) (done.toFloat() / job.source.size).coerceAtMost(1f) else 0f
                _view.value = ImportView(job.draft.name, number, total, share, waiting)
            }
            try {
                show(0)
                val facts = probe(job.source)
                val result = pack(key, job, facts, prints, ::show)
                val twin = (result as? PackResult.Duplicate)?.twin?.takeIf { !(it.sure && job.leftover) }
                synchronized(this) {
                    summary = if (twin == null) ImportSummary(summary.added + 1, summary.known, summary.failed) else ImportSummary(summary.added, summary.known + (job to twin), summary.failed)
                    if (twin == null) settled += job
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Один негодный файл не должен мешать остальным.
                if (e !is IOException && e !is SecurityException) ErrorLog.write("Шифрование файла", e)
                synchronized(this) { summary = ImportSummary(summary.added, summary.known, summary.failed + (job to e)) }
            }
            val isShort = synchronized(this) {
                current = null
                queue.size < LONG
            }
            if (isShort || System.nanoTime() - rememberedAt > REMEMBER_EVERY) remember(key)
        }
    }

    /**
     * Шифрование быстрее отправки, и очередь может занять всю память телефона. Тогда надо не бросать остальные
     * файлы, а подождать, пока уйдут первые.
     */
    private suspend fun pack(key: ArchiveKey, job: ImportJob, facts: Facts, prints: Prints, show: (Long, Boolean) -> Unit): PackResult {
        while (true) try {
            return packer.pack(key, job.chatId, job.source, facts, job.draft, prints) { show(it, false) }
        } catch (e: NoRoomException) {
            if (outbox.items.isEmpty()) throw e
            show(0, true)
            delay(1000)
        }
    }

    /** Записывает в память телефона всё, что ещё не принято или о чём человек пока не знает. */
    private fun remember(key: ArchiveKey) = synchronized(writing) {
        val (left, done) = synchronized(this) { (listOfNotNull(current) + queue + summary.unsettled) to settled.toList().also { settled.clear() } }
        ledger.write(key, left.map { LedgerEntry(it.chatId, it.place, it.draft.name, it.draft.category, it.draft.comment, it.draft.created?.toString().orEmpty()) })
        rememberedAt = System.nanoTime()
        // Только теперь файл точно не понадобится: после перезапуска его уже не станут искать.
        done.forEach { forgotten(it.place) }
    }

    private companion object {
        /** Длинный список после каждого файла не переписываем: уже принятый при повторе узнается по отпечатку. */
        const val LONG = 300
        const val REMEMBER_EVERY = 5_000_000_000L
    }
}
