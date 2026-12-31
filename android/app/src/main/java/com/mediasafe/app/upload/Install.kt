package com.mediasafe.app.upload

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.mediasafe.app.App
import com.mediasafe.app.work.PageClosedException
import com.mediasafe.app.work.Web
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** Страница выпусков на GitHub. О пользователе в запросе ничего нет. */
object GitHub : Web {
    override fun open(address: String): InputStream {
        val connection = (URL(address).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "MediaSafe")
        }
        try {
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) throw PageClosedException()
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")
            return object : FilterInputStream(connection.inputStream) {
                override fun close() = super.close().also { connection.disconnect() }
            }
        } catch (e: IOException) {
            connection.disconnect()
            throw e
        }
    }
}

/** Установщик Android отказался взять новую версию. */
class NotInstalledException(cause: Exception) : IOException(cause)

/** Отдаёт новую версию установщику Android. Дальше спросит уже он сам. */
object Installing {
    /** Разрешено ли приложению ставить обновления. */
    fun isAllowed(context: Context) = context.packageManager.canRequestPackageInstalls()

    /** Страница Android, где это разрешают. */
    fun leavePage(context: Context) = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", context.packageName, null))

    /** @throws NotInstalledException установщик не взял файл. */
    fun start(context: Context, file: File) = try {
        commit(context, file)
    } catch (e: IOException) {
        throw NotInstalledException(e)
    } catch (e: RuntimeException) {
        throw NotInstalledException(e)
    }

    private fun commit(context: Context, file: File) {
        val installer = context.packageManager.packageInstaller
        // Незаконченное с прошлого раза место занимает, а пользы от него нет.
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(file.length())
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("app", 0, file.length()).use { target ->
                file.inputStream().use { it.copyTo(target) }
                session.fsync(target)
            }
            val answer = PendingIntent.getBroadcast(context, id, Intent(context, InstallReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            session.commit(answer.intentSender)
        }
    }
}

/** Ответ установщика: ему нужно согласие, или что-то не вышло. */
class InstallReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as App
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                app.goingAway()
                intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS -> app.installing.value = ""
            PackageInstaller.STATUS_FAILURE_ABORTED -> app.installing.value = "Установку отменили. Обновить можно в любое время."
            PackageInstaller.STATUS_FAILURE_BLOCKED -> app.installing.value = "Телефон не дал установить обновление. На Samsung это делает «Автоблокировка»: она в настройках телефона, в разделе «Безопасность»."
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> app.installing.value = "Эта версия не подходит вашему телефону."
            PackageInstaller.STATUS_FAILURE_STORAGE -> app.installing.value = "В телефоне закончилась память."
            else -> app.installing.value = "Установить не получилось. Попробуйте ещё раз."
        }
    }
}

/** Приложение только что обновили. Android его закрыл, и уведомление помогает вернуться. */
class ReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as App
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED && !app.isShown) app.notifier.updated()
    }
}
