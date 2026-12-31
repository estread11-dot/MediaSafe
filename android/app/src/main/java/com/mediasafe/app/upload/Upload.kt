package com.mediasafe.app.upload

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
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
import com.mediasafe.app.BuildConfig
import com.mediasafe.app.MainActivity
import com.mediasafe.app.R
import com.mediasafe.app.ui.Words
import com.mediasafe.app.work.UploadView
import com.mediasafe.app.work.WaitsWifiException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Уведомление о ходе работы. Названий материалов в нём нет: его видно и на запертом телефоне. */
class Notifier(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    init {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Ход отправки", NotificationManager.IMPORTANCE_LOW))
        manager.createNotificationChannel(NotificationChannel(OPENED, "Открытые видео", NotificationManager.IMPORTANCE_LOW))
    }

    /** Из приложения вышли, а в нём остались видео без шифрования. Названий здесь нет: уведомление видно и на запертом телефоне. */
    fun opened(count: Int, size: Long) {
        val erase = PendingIntent.getBroadcast(context, 0, Intent(context, EraseReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        manager.notify(
            OPENED_ID,
            Notification.Builder(context, OPENED).setSmallIcon(R.drawable.ic_lock_open).setContentTitle("Открытых видео: $count").setContentText("Лежат в приложении без шифрования, ${Words.size(size)}")
                .setContentIntent(home()).setOnlyAlertOnce(true).setShowWhen(false)
                .addAction(Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_delete), "Удалить", erase).build()).build(),
        )
    }

    fun forgetOpened() = manager.cancel(OPENED_ID)

    /** Android закрыл приложение, чтобы поставить новую версию. */
    fun updated() = manager.notify(
        UPDATED_ID,
        Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_check).setContentTitle("МедиаСейф обновлён до ${BuildConfig.VERSION_NAME}").setContentText("Нажмите, чтобы открыть")
            .setContentIntent(home()).setAutoCancel(true).build(),
    )

    fun forgetUpdated() = manager.cancel(UPDATED_ID)

    private fun home() = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    fun progress(title: String, text: String, percent: Int): Notification = Notification.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.ic_cloud)
        .setContentTitle(title)
        .setContentText(text)
        .setProgress(100, percent, percent == 0)
        .setContentIntent(home())
        .setOnlyAlertOnce(true)
        .setOngoing(true)
        .build()

    private companion object {
        const val CHANNEL = "progress"
        const val OPENED = "opened"
        const val OPENED_ID = 7
        const val UPDATED_ID = 8
    }
}

/** Просит систему не усыплять приложение, пока у него есть дело, и разбудить его, когда появится сеть. */
class UploadScheduler(private val context: Context, private val scope: CoroutineScope) {
    private val turn = Mutex()

    /** Есть что отправлять. */
    fun kick(): Job = scope.launch { turn.withLock { enqueue(UPLOAD, UploadWorker::class.java, NetworkType.CONNECTED) } }

    /** Есть что шифровать. Сеть для этого не нужна. */
    fun hold(): Job = scope.launch { turn.withLock { enqueue(SEAL, SealWorker::class.java, NetworkType.NOT_REQUIRED) } }

    /** Есть видео, которые надо скачать и открыть. */
    fun open(network: NetworkType): Job = scope.launch { turn.withLock { enqueue(OPEN, OpenWorker::class.java, network) } }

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
        const val OPEN = "open"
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

/** Скачивание видео, которым доверяют. */
class OpenWorker(context: Context, params: WorkerParameters) : KeepingWorker(context, params) {
    override val id = 3
    override val quietMillis = 2000L
    override fun busy() = app.engine.trusted.view.value.let { it.left > 0 && it.trouble !is WaitsWifiException }
    override fun moving() = app.engine.trusted.view.value.let { it.id.isNotEmpty() && it.trouble == null }
    override suspend fun finished() = app.engine.account.eraseCache()

    override fun notice(): Notification {
        val view = app.engine.trusted.view.value
        return app.notifier.progress("Сохраняю открытые видео", "Осталось: ${view.left}", (view.fraction * 100).toInt())
    }
}

/** Кнопка «Удалить» в уведомлении. Работает и при запертом архиве, и когда приложение уже закрыли. */
class EraseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as App
        val result = goAsync()
        app.scope.launch {
            app.engine.trusted.forgetAll()
            app.notifier.forgetOpened()
        }.invokeOnCompletion { result.finish() }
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
