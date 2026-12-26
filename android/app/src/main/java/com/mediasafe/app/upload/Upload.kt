package com.mediasafe.app.upload

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.mediasafe.app.App
import com.mediasafe.app.MainActivity
import com.mediasafe.app.R
import com.mediasafe.app.ui.Words
import com.mediasafe.app.work.UploadView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

/** Уведомление о ходе работы. Названий материалов в нём нет: его видно и на запертом телефоне. */
class Notifier(private val context: Context) {
    init {
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Ход отправки", NotificationManager.IMPORTANCE_LOW))
    }

    fun progress(title: String, text: String, percent: Int): Notification = Notification.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.ic_cloud)
        .setContentTitle(title)
        .setContentText(text)
        .setProgress(100, percent, percent == 0)
        .setContentIntent(PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .setOnlyAlertOnce(true)
        .setOngoing(true)
        .build()

    private companion object {
        const val CHANNEL = "progress"
    }
}

/** Просит систему не усыплять приложение, пока у него есть дело, и разбудить его, когда появится сеть. */
class UploadScheduler(private val context: Context, private val scope: CoroutineScope) {
    private val turn = Mutex()

    /** Есть что отправлять. */
    fun kick(): Job = scope.launch { turn.withLock { enqueue(UPLOAD, UploadWorker::class.java, NetworkType.CONNECTED) } }

    /** Есть что шифровать. Сеть для этого не нужна. */
    fun hold(): Job = scope.launch { turn.withLock { enqueue(SEAL, SealWorker::class.java, NetworkType.NOT_REQUIRED) } }

    private fun enqueue(name: String, worker: Class<out CoroutineWorker>, network: NetworkType) {
        val work = WorkManager.getInstance(context)
        val states = work.getWorkInfosForUniqueWork(name).get().map { it.state }
        val policy = when {
            WorkInfo.State.RUNNING !in states -> ExistingWorkPolicy.REPLACE
            WorkInfo.State.BLOCKED in states -> return
            else -> ExistingWorkPolicy.APPEND_OR_REPLACE
        }
        val request = OneTimeWorkRequest.Builder(worker)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        work.enqueueUniqueWork(name, policy, request).result.get()
    }

    private companion object {
        const val UPLOAD = "upload"
        const val SEAL = "seal"
    }
}

/** Сама работа идёт в приложении, а задание лишь держит его на плаву, пока дело не кончится. */
abstract class KeepingWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    protected val app = context.applicationContext as App

    /** Осталось ли что-нибудь сделать. */
    protected abstract fun busy(): Boolean

    /** Дело движется, а не ждёт связи или места. */
    protected abstract fun moving(): Boolean
    protected abstract fun notice(): Notification
    protected abstract val id: Int

    /** На мелкое дело уведомление не нужно: оно только мелькнёт. */
    protected abstract val quietMillis: Long
    protected open suspend fun finished() = Unit

    override suspend fun doWork(): Result = coroutineScope {
        app.connect()
        val notification = launch { showProgress() }
        var quiet = 0
        // Ждать нечего: отпускаем систему, она разбудит нас снова.
        while (busy() && quiet < PATIENCE) {
            delay(500)
            quiet = if (moving()) 0 else quiet + 1
        }
        notification.cancel()
        if (busy()) Result.retry() else Result.success().also { finished() }
    }

    override suspend fun getForegroundInfo() = ForegroundInfo(id, notice(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    /** Пока видно уведомление, Android не прерывает работу, даже если приложение закрыли. */
    private suspend fun showProgress() {
        try {
            delay(quietMillis)
            while (true) {
                setForeground(getForegroundInfo())
                delay(1500)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalStateException) {
            // Из фона Android не даёт показать такое уведомление. Работа идёт обычным заданием.
        }
    }

    private companion object {
        /** Сорок секунд, если считать половинами. */
        const val PATIENCE = 80
    }
}

/** Отправка очереди в Telegram. */
class UploadWorker(context: Context, params: WorkerParameters) : KeepingWorker(context, params) {
    override val id = 1
    override val quietMillis = 0L
    override fun busy() = app.engine.outbox.items.any { it.id !in app.engine.uploader.refused.value }
    override fun moving() = app.engine.uploader.view.value.phase == UploadView.Phase.WORKING
    override suspend fun finished() = app.engine.account.eraseCache()

    override fun notice(): Notification {
        val view = app.engine.uploader.view.value
        val current = app.engine.outbox.items.firstOrNull { it.id == view.current }
        val percent = if (current == null || current.size == 0L) 0 else (100 * view.done / current.size).toInt()
        return app.notifier.progress("Отправляю зашифрованные файлы", "Осталось: ${Words.files(app.engine.outbox.items.size)}", percent)
    }
}

/** Шифрование выбранных файлов и всего, что снято камерой. */
class SealWorker(context: Context, params: WorkerParameters) : KeepingWorker(context, params) {
    override val id = 2
    override val quietMillis = 2000L
    override fun busy() = app.encrypting.value > 0 || app.engine.importer.view.value != null
    override fun moving() = app.encrypting.value > 0 || app.engine.importer.view.value?.waiting == false

    override fun notice(): Notification {
        val view = app.engine.importer.view.value
        val text = if (view == null) "Снятое камерой" else "Осталось: ${Words.files(view.total - view.number + 1)}"
        return app.notifier.progress(if (view?.waiting == true) "Жду места в памяти телефона" else "Шифрую файлы", text, ((view?.fraction ?: 0f) * 100).toInt())
    }
}

/** Продолжает отправку после перезагрузки телефона. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext as App
        if (app.engine.outbox.items.isEmpty()) return
        val result = goAsync()
        app.uploads.kick().invokeOnCompletion { result.finish() }
    }
}
