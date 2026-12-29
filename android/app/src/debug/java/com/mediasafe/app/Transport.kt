package com.mediasafe.app

import android.content.Context
import com.mediasafe.app.fake.FakeCloud
import com.mediasafe.app.fake.FakeTdlib
import com.mediasafe.app.telegram.TdLibrary
import com.mediasafe.app.telegram.TdTransport
import java.io.File
import kotlin.concurrent.thread

/**
 * Учебный Telegram вместо настоящего, чтобы пройти все экраны без аккаунта: `gradlew assembleDebug -Pdemo`.
 * Подходит любой номер, любой код, кроме 00000, и облачный пароль «1234». То, что «лежит в Telegram», хранится
 * в папке files/server. Её можно перенести на компьютер учебной программе для Windows и обратно. Файл
 * files/offline отключает связь, число в files/speed задаёт скорость, байт в секунду. Готовый архив с компьютера кладут
 * во внутреннюю папку: `run-as com.mediasafe.app.debug tar xf /data/local/tmp/server.tar -C files`.
 */
fun telegramTransport(context: Context): TdTransport {
    if (!BuildConfig.DEMO) return TdLibrary
    val files = context.filesDir.takeIf { File(it, "server").exists() } ?: context.getExternalFilesDir(null) ?: context.filesDir
    val cloud = FakeCloud(File(files, "server")).apply {
        cloudPassword = "1234"
        bytesPerSecond = File(files, "speed").takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull() ?: 6_000_000
        if (chats.isEmpty()) {
            addChat("Мои материалы")
            addChat("Семейный архив").members = 4
            addChat("Рабочий канал", channel = true)
            addChat("Лесные звери").address = "lesnye_zveri"
            save()
        }
    }
    cloud.papers = TrainingPapers.all
    val library = FakeTdlib(cloud)
    thread(isDaemon = true) {
        while (true) {
            Thread.sleep(400)
            // Команды владельца, который зашёл в обычный Telegram: «vanish 4» стирает последние сообщения, «drown» всю группу.
            File(files, "act").takeIf { it.exists() }?.let { act ->
                val (word, count) = act.readText().trim().split(' ').let { it[0] to it.getOrNull(1)?.toInt() }
                act.delete()
                val chat = cloud.chats[0]
                if (word == "vanish") library.deleteByHand(chat, chat.messages.takeLast(count ?: 1).map { it.id }) else if (word == "drown") library.deleteByHand(chat)
            }
            val online = !File(files, "offline").exists()
            if (online == cloud.online) continue
            cloud.online = online
            library.setOnline(online)
        }
    }
    return library
}

