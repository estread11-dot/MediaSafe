package com.mediasafe.app

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.work.NetworkType
import com.mediasafe.app.media.Music
import com.mediasafe.app.media.Probe
import com.mediasafe.app.media.UriSource
import com.mediasafe.app.papers.PaperPainter
import com.mediasafe.app.storage.KeystoreCipher
import com.mediasafe.app.storage.LockState
import com.mediasafe.app.storage.Options
import com.mediasafe.app.storage.WorkCipher
import com.mediasafe.app.telegram.DeviceInfo
import com.mediasafe.app.telegram.SignIn
import com.mediasafe.app.telegram.TdError
import com.mediasafe.app.telegram.putTyped
import com.mediasafe.app.upload.Notifier
import com.mediasafe.app.upload.UploadScheduler
import com.mediasafe.app.work.Recordings
import com.mediasafe.app.work.Updates
import com.mediasafe.app.work.WaitsWifiException
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class App : Application() {

    /** Живёт дольше экранов: шифрование и отправка не должны прерваться, если приложение свернули. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val home by lazy { File(noBackupFilesDir, "safe") }

    /** Внутренняя память приложения: галерея, Google Фото и резервные копии сюда не заглядывают. */
    val engine by lazy {
        Engine(
            home = home,
            transport = telegramTransport(this),
            cipher = WorkCipher(File(home, "device.bin"), KeystoreCipher("mediasafe")),
            keyCipher = KeystoreCipher("mediasafe-archive"),
            device = DeviceInfo("МедиаСейф, ${Build.MANUFACTURER} ${Build.MODEL}", "Android ${Build.VERSION.RELEASE}", BuildConfig.VERSION_NAME),
            probe = Probe::look,
            scope = scope,
        ).also { engine ->
            engine.importer.finder = { place -> if (place.isEmpty()) null else UriSource(this, Uri.parse(place)) }
            engine.importer.forgotten = ::giveBack
            engine.papers.canRead = PaperPainter::canRead
            engine.trusted.isCostly = { isCostly(engine.options.state.value) }
        }
    }

    /** Здесь камера пишет видео, пока оно не переедет в архив. Это тоже шифр. */
    val scratches by lazy { File(noBackupFilesDir, "scratch") }
    val recordings by lazy { Recordings(scratches, engine.drafts) { Probe.movie(it.source(), "video/mp4") } }

    /** Сколько снятого шифруется прямо сейчас. Пока это не ноль, системе нельзя закрывать приложение. */
    val encrypting = MutableStateFlow(0)
    val notifier by lazy { Notifier(this) }

    /** Новые версии приложения. */
    val updates by lazy { Updates(File(cacheDir, "update"), BuildConfig.VERSION_CODE, releaseWeb(this)) }

    /** Чем кончилась установка новой версии. Пусто, если всё хорошо или ещё не ставили. */
    val installing = MutableStateFlow("")
    val music by lazy { Music(this) }
    val uploads by lazy { UploadScheduler(this, scope) }

    @Volatile
    private var shown = 0

    /** Приложение сейчас на экране. */
    val isShown get() = shown > 0
    private var leftAt = 0L
    private var locking: Job? = null

    /** Приложение само открыло окно выбора файла или разрешения: уход туда — это не уход пользователя. */
    @Volatile
    private var awayUntil = 0L

    private var connected = false

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(Watcher())
    }

    /** Подключается к Telegram и запускает очередь. Повторные вызовы ничего не делают. */
    @Synchronized
    fun connect() {
        engine.start()
        if (connected) return
        connected = true
        watchNetwork()
        scope.launch { watchUpdates() }
        // Пока есть что отправлять, система не даёт приложению уснуть.
        scope.launch { engine.outbox.state.map { it.isNotEmpty() }.distinctUntilChanged().collect { if (it) uploads.kick() } }
        scope.launch { combine(engine.importer.view, encrypting) { view, count -> view != null || count > 0 }.distinctUntilChanged().collect { if (it) uploads.hold() } }
        scope.launch {
            // Очередь ждёт Wi-Fi: система разбудит приложение, только когда он появится.
            engine.trusted.view.map { if (it.left == 0) null else if (it.trouble is WaitsWifiException) NetworkType.UNMETERED else if (it.trouble == null) NetworkType.CONNECTED else null }
                .distinctUntilChanged().collect { if (it != null) uploads.open(it) }
        }
        // Видео открылось или стёрлось, когда приложения уже нет на экране: в уведомлении должно быть то, что есть на самом деле.
        scope.launch { engine.trusted.state.map { known -> known.values.count { it.ready } }.distinctUntilChanged().drop(1).collect { if (!isShown) remind() } }
        // Видео, которое не успело переехать в архив в прошлый раз, переедет сейчас.
        scope.launch { engine.lock.state.collect { if (it == LockState.OPEN) settleRecordings() } }
        // Архив отвязали от телефона: ключа здесь быть уже не должно, даже ради музыки и открытых видео.
        scope.launch {
            engine.lock.state.collect {
                if (it != LockState.EMPTY) return@collect
                engine.trusted.hold()
                withContext(Dispatchers.Main) { music.stop() }
            }
        }
    }

    /** Задержать закрытие Android не даёт, поэтому об открытых видео напоминает уведомление. */
    private fun remind() = engine.trusted.onDisk().let { (count, size) -> if (count > 0) notifier.opened(count, size) else notifier.forgetOpened() }

    /** Дважды в день узнаёт, нет ли новой версии, если это разрешено. */
    private suspend fun watchUpdates() {
        updates.sweep()
        delay(FIRST_CHECK)
        while (true) {
            if (engine.options.state.value.checkUpdates) try {
                updates.check()
            } catch (_: IOException) {
                // Нет связи или страница закрыта. Спросим в другой раз, беспокоить этим незачем.
            }
            delay(NEXT_CHECK)
        }
    }

    /** Переносит записанные видео в архив. Правда, если перенеслись все. */
    suspend fun settleRecordings(): Boolean {
        if (recordings.left.value == 0) return true
        val key = engine.lock.lease() ?: return false
        encrypting.update { it + 1 }
        try {
            // Место важнее копий, которые можно скачать снова.
            engine.cache.shrink((RECORDING_ROOM - scratches.usableSpace).coerceAtLeast(0))
            recordings.settle(key)
            return true
        } catch (_: IOException) {
            return false
        } finally {
            encrypting.update { it - 1 }
            key.erase()
        }
    }

    /** Просит систему не отбирать доступ к выбранным файлам: приложение могут закрыть раньше, чем оно их прочитает. */
    fun askToKeep(uri: Uri) = try {
        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    } catch (_: SecurityException) {
        // Не каждое хранилище это разрешает. Тогда файл читается, только пока приложение открыто.
    }

    private fun giveBack(place: String) {
        if (place.isNotEmpty()) try {
            contentResolver.releasePersistableUriPermission(Uri.parse(place), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
        }
    }

    /** За нынешнюю сеть платят по объёму, а скачивать по ней видео не разрешали. */
    fun isCostly(options: Options) = !options.nextAheadMobile && getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered

    fun goingAway() {
        awayUntil = SystemClock.elapsedRealtime() + AWAY_MILLIS
    }

    private fun watchNetwork() = getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                report("networkTypeOther")
                // Мог появиться Wi-Fi, которого ждут открытые видео.
                engine.trusted.wake()
            }
            override fun onLost(network: Network) = report("networkTypeNone")
        },
    )

    /** Подсказывает TDLib, что сеть сменилась, чтобы она не ждала ответа по старому соединению. */
    private fun report(network: String) {
        if (engine.account.state.value is SignIn.NeedKeys) return
        scope.launch {
            try {
                engine.td.call("setNetworkType") { putTyped("type", network) }
            } catch (_: TdError) {
            }
        }
    }

    /** Запирает архив, когда пользователь ушёл из приложения и не вернулся за отведённое время. */
    private inner class Watcher : ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            if (shown++ > 0) return
            locking?.cancel()
            notifier.forgetOpened()
            notifier.forgetUpdated()
            // Пока приложения не было на экране, система могла его усыпить, и таймер не сработал.
            if (leftAt != 0L && SystemClock.elapsedRealtime() >= deadline()) lockNow()
            leftAt = 0
            awayUntil = 0
        }

        override fun onActivityStopped(activity: Activity) {
            if (--shown > 0 || activity.isChangingConfigurations) return
            leftAt = SystemClock.elapsedRealtime()
            remind()
            locking = scope.launch {
                delay((deadline() - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                lockNow()
            }
        }

        private fun deadline() = maxOf(leftAt + engine.options.state.value.lockAfterMinutes * 60_000L, awayUntil)

        private fun lockNow() {
            if (engine.lock.state.value == LockState.OPEN) engine.lock.lock()
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    private companion object {
        /** Столько даётся, чтобы выбрать файлы или ответить на вопрос системы. */
        const val AWAY_MILLIS = 5 * 60_000L

        const val FIRST_CHECK = 10_000L
        const val NEXT_CHECK = 12 * 3_600_000L

        /** Столько места стоит освободить ради записанного видео. */
        const val RECORDING_ROOM = 2L shl 30
    }
}
