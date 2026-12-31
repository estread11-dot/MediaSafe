package com.mediasafe.app

import com.mediasafe.app.crypto.OpenReader
import com.mediasafe.app.crypto.Reader
import com.mediasafe.app.crypto.SealedReader
import com.mediasafe.app.fake.FakeChat
import com.mediasafe.app.storage.DeviceCipher
import com.mediasafe.app.storage.VaultSilentException
import com.mediasafe.app.vault.ItemCard
import com.mediasafe.app.work.NoRoomException
import com.mediasafe.app.work.Originals
import com.mediasafe.app.work.TrustView
import com.mediasafe.app.work.Trusted
import com.mediasafe.app.work.WaitsWifiException
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Видео, которым доверяют: открытые файлы внутри приложения, их очередь и уборка за ними. И то, что скачивается заранее. */
class TrustedTest : Lab() {
    private fun opened(device: Device) = File(device.folder, "opened").listFiles().orEmpty()
    private suspend fun ready(device: Device, count: Int) = until("открытых видео $count") { device.engine.trusted.state.value.values.count { it.ready } == count }

    private fun all(reader: Reader): ByteArray = reader.use {
        ByteArray(it.length.toInt()).also { data ->
            var at = 0
            while (at < data.size) at += it.read(at.toLong(), data, at, data.size - at)
        }
    }

    /** Три видео в Telegram. В кеше ничего нет: всё пришлось бы скачивать. */
    private suspend fun filled(size: Int = 2_500_000): Triple<Device, FakeChat, List<ItemCard>> {
        val (device, chat) = newArchive()
        val videos = listOf("Бежит.mp4", "Спит.mp4", "Река.mp4").map { packed(device, chat, it, size) }
        sent(device)
        device.engine.cache.clear()
        return Triple(device, chat, videos)
    }

    @Test
    fun `видео ложится обычным файлом и уходит без следа`() = runBlocking {
        val (device, chat, videos) = filled()
        val (engine, run) = device.engine to videos[0]
        engine.trusted.trust(chat.chatId, videos.take(2))
        ready(device, 2)
        // Файл побайтно тот же, лежит во внутренней папке, и названия на нём нет. Список, который о нём помнит, не прочитать.
        assertEquals(setOf("${run.id}.open", "${videos[1].id}.open"), opened(device).map { it.name }.toSet())
        assertArrayEquals(content("Бежит.mp4", 2_500_000), File(device.folder, "opened/${run.id}.open").readBytes())
        assertEquals(2 to 5_000_000L, engine.trusted.onDisk())
        assertFalse(run.id in String(File(device.folder, "trusted.bin").readBytes()))
        // Второй раз, зашифрованным, оно в памяти телефона не нужно.
        assertFalse(engine.originals.isHere(run))
        engine.play(chat.chatId, run).let { reader ->
            assertTrue(reader is OpenReader)
            assertArrayEquals(content("Бежит.mp4", 2_500_000), all(reader))
        }

        engine.trusted.forget { it.id == run.id }
        engine.play(chat.chatId, run).use { assertTrue(it is SealedReader) }
        assertEquals(1, opened(device).size)
        // Удалили из архива: открытый файл тоже не нужен.
        engine.erase(chat.chatId, videos[1])
        assertEquals(0 to 0L, engine.trusted.onDisk())
        assertEquals(0, opened(device).size)
        assertFalse(File(device.folder, "trusted.bin").exists())
        assertArrayEquals(content("Бежит.mp4", 2_500_000), device.read(chat, run))
    }

    @Test
    fun `очередь идёт и под замком, а если архив заперли нарочно, ждёт`() = runBlocking {
        val (device, chat, videos) = filled(12_000_000)
        val engine = device.engine
        cloud.downloadMillis = 40
        engine.trusted.trust(chat.chatId, videos.take(1))
        until("началось") { engine.trusted.view.value.fraction > 0.2f }
        // Телефон положили в карман, и архив заперся сам. Видео докачается.
        engine.lock.lock()
        ready(device, 1)
        assertArrayEquals(content("Бежит.mp4", 12_000_000), File(device.folder, "opened/${videos[0].id}.open").readBytes())

        assertTrue(engine.lock.unlock(Device.PASSWORD))
        until("каталог открыт") { engine.catalog.state.value != null }
        engine.trusted.trust(chat.chatId, videos.drop(1))
        until("второе началось") { engine.trusted.view.value.let { it.id == videos[1].id && it.fraction > 0.75f } }
        assertEquals(2, engine.trusted.view.value.left)
        // Нажали на замок: ключа в памяти остаться не должно, и очередь встаёт.
        engine.lock.lock()
        engine.trusted.hold()
        until("очередь встала") { engine.trusted.view.value.id.isEmpty() }
        val part = File(device.folder, "opened/${videos[1].id}.part")
        val started = part.length()
        assertTrue("$started", started > 2_000_000)
        delay(300)
        assertEquals(started, part.length())

        // Телефон выключился внезапно, и конец файла записаться не успел: там нули.
        val step = 8L shl 20
        RandomAccessFile(part, "rw").use {
            it.seek((started - 1) / step * step)
            it.write(ByteArray((started - it.filePointer).toInt()))
        }

        // Открыли, и она продолжает с последнего надёжного места, а не качает заново.
        cloud.downloadMillis = 0
        val before = device.td.fetched.get()
        assertTrue(engine.lock.unlock(Device.PASSWORD))
        ready(device, 3)
        assertTrue(device.td.fetched.get() - before < 24_000_000 - started + step + 1_500_000)
        assertArrayEquals(content("Спит.mp4", 12_000_000), File(device.folder, "opened/${videos[1].id}.open").readBytes())
        until("очередь пуста") { engine.trusted.view.value == TrustView() }
    }

    @Test
    fun `после перезапуска о них спрашивают один раз`() = runBlocking {
        val (device, chat, videos) = filled(12_000_000)
        device.engine.trusted.trust(chat.chatId, videos.take(1))
        ready(device, 1)
        cloud.downloadMillis = 60
        device.engine.trusted.trust(chat.chatId, videos.subList(1, 2))
        until("второе началось") { device.engine.trusted.view.value.let { it.id == videos[1].id && it.fraction > 0.1f } }
        device.crash()
        cloud.downloadMillis = 0

        device.start()
        assertTrue(device.engine.trusted.isLeft)
        assertEquals(2, device.engine.trusted.onDisk().first)
        // Решили оставить. Больше об этих не спрашивают, а недокачанное продолжается, когда архив откроют.
        device.engine.trusted.keep()
        assertFalse(device.engine.trusted.isLeft)
        assertTrue(device.engine.lock.unlock(Device.PASSWORD))
        ready(device, 2)
        device.crash()
        device.start()
        assertFalse(device.engine.trusted.isLeft)
        until("каталог закрыт") { device.engine.catalog.state.value == null }

        // Появилось новое, и вопрос возвращается. Стереть можно и при запертом архиве.
        assertTrue(device.engine.lock.unlock(Device.PASSWORD))
        until("каталог открыт") { device.engine.catalog.state.value != null }
        device.engine.trusted.trust(chat.chatId, videos.drop(2))
        ready(device, 3)
        device.crash()
        // Android сам очистил один из файлов.
        File(device.folder, "opened/${videos[0].id}.open").delete()
        File(device.folder, "opened/чужое.part").writeText("обрывок")
        device.start()
        assertTrue(device.engine.trusted.isLeft)
        assertEquals(2 to 24_000_000L, device.engine.trusted.onDisk())
        device.engine.trusted.forget { true }
        assertEquals(0, opened(device).size)
        assertFalse(device.engine.trusted.isLeft)
    }

    @Test
    fun `отмена оставляет готовое, а без места очередь ждёт`() = runBlocking {
        val (device, chat, videos) = filled(12_000_000)
        val trusted = device.engine.trusted
        trusted.trust(chat.chatId, videos.take(1))
        ready(device, 1)
        cloud.downloadMillis = 60
        trusted.trust(chat.chatId, videos.drop(1))
        until("второе началось") { trusted.view.value.let { it.id == videos[1].id && it.fraction > 0.1f } }
        trusted.forget { !it.ready }
        assertEquals(setOf(videos[0].id), trusted.state.value.keys)
        assertEquals(1, opened(device).size)
        cloud.downloadMillis = 0

        val real = trusted.freeSpace
        trusted.freeSpace = { 1000 }
        assertTrue(trusted.lacking(videos.drop(1)) > 24_000_000)
        trusted.trust(chat.chatId, videos.drop(1))
        until("места нет") { trusted.view.value.trouble is NoRoomException }
        assertEquals(1, opened(device).size)
        trusted.freeSpace = real
        trusted.retry()
        ready(device, 3)
    }

    @Test
    fun `по мобильной сети очередь ждёт Wi-Fi, пока не разрешат`() = runBlocking {
        val (device, chat, videos) = filled(12_000_000)
        val trusted = device.engine.trusted
        var mobile = false
        trusted.isCostly = { mobile }
        cloud.downloadMillis = 40
        trusted.trust(chat.chatId, videos.take(2))
        until("началось") { trusted.view.value.let { it.id == videos[0].id && it.fraction > 0.1f } }
        // Вышли из дома, и Wi-Fi остался там.
        mobile = true
        until("ждёт Wi-Fi") { trusted.view.value.trouble is WaitsWifiException }
        delay(200)
        val some = device.td.fetched.get()
        delay(300)
        assertEquals(some, device.td.fetched.get())

        // О третьем просят уже в мобильной сети. Значит, по ней и скачивать, и остальные его не держат.
        cloud.downloadMillis = 0
        trusted.trust(chat.chatId, videos.drop(2))
        ready(device, 1)
        assertTrue(trusted.state.value.getValue(videos[2].id).ready)
        until("остальные ждут") { trusted.view.value.let { it.trouble is WaitsWifiException && it.left == 2 } }
        // Ждать не стали.
        trusted.goMobile()
        ready(device, 3)
        assertArrayEquals(content("Бежит.mp4", 12_000_000), File(device.folder, "opened/${videos[0].id}.open").readBytes())
    }

    @Test
    fun `видео, которое не открыть, остальных не держит`() = runBlocking {
        val (device, chat, videos) = filled(300_000)
        val trusted = device.engine.trusted
        val huge = packed(device, chat, "Огромное.mp4", 12_000_000)
        sent(device)
        val real = trusted.freeSpace
        trusted.freeSpace = { (512L shl 20) + 5_000_000 }
        trusted.trust(chat.chatId, listOf(huge) + videos)
        ready(device, 3)
        until("огромное ждёт места") { trusted.view.value.let { it.trouble is NoRoomException && it.left == 1 } }
        trusted.freeSpace = real
        trusted.retry()
        ready(device, 4)
        until("очередь пуста") { trusted.view.value == TrustView() }
    }

    @Test
    fun `отказались, пока видео дописывалось, и от него ничего не осталось`() = runBlocking {
        val (device, chat, videos) = filled(300_000)
        val trusted = device.engine.trusted
        repeat(30) { attempt ->
            until("очередь пуста") { trusted.view.value == TrustView() }
            trusted.trust(chat.chatId, videos.take(1))
            // Отказ приходится то на последний кусок, то на сброс, то на только что готовый файл.
            val end = System.nanoTime() + 5_000_000_000
            while (trusted.view.value.fraction < 1f && trusted.state.value[videos[0].id]?.ready != true && System.nanoTime() < end) Thread.onSpinWait()
            if (attempt % 3 > 0) Thread.sleep(attempt % 3L)
            trusted.forget { true }
            assertEquals(0, trusted.state.value.size)
            assertEquals(emptyList<String>(), opened(device).map { it.name })
        }
    }

    @Test
    fun `молчание хранилища при запуске открытых видео не стирает`() = runBlocking {
        val (device, chat, videos) = filled(300_000)
        val engine = device.engine
        engine.trusted.trust(chat.chatId, videos.take(2))
        ready(device, 2)
        val vault = object : DeviceCipher {
            var silent = true
            override fun protect(data: ByteArray) = if (silent) throw VaultSilentException(IllegalStateException()) else ReversingCipher.protect(data)
            override fun unprotect(data: ByteArray) = if (silent) throw VaultSilentException(IllegalStateException()) else ReversingCipher.unprotect(data)
        }
        fun again() = Trusted(File(device.folder, "opened"), File(device.folder, "trusted.bin"), vault, engine.lock, engine.catalog, engine.originals, engine.cache)
        val trusted = again()
        // Чьи это файлы, сейчас не узнать, но трогать их нельзя, и список под ними тоже.
        assertEquals(0 to 2, trusted.state.value.size to opened(device).size)
        trusted.trust(chat.chatId, videos.drop(2))
        trusted.wake()
        assertEquals(2, opened(device).size)
        vault.silent = false
        trusted.wake()
        assertEquals(videos.map { it.id }.toSet(), trusted.state.value.keys)
        assertEquals(2 to 600_000L, trusted.onDisk())

        // А если попросили стереть, хранилище этому не помеха.
        vault.silent = true
        val later = again()
        later.forgetAll()
        assertEquals(0, opened(device).size)
        assertFalse(File(device.folder, "trusted.bin").exists())
    }

    @Test
    fun `следующее видео скачивается заранее, сначала начало и конец`() = runBlocking {
        val (device, chat, videos) = filled(12_000_000)
        val engine = device.engine
        // Первые куски и самый последний из каждой части: этого плееру хватит, чтобы начать.
        engine.originals.warm(chat.chatId, videos[0], Originals.START + 1) { }
        assertFalse(engine.originals.isHere(videos[0]))
        val some = device.td.fetched.get()
        assertTrue("$some", some in 3_000_000..6_000_000)
        engine.originals.open(chat.chatId, videos[0]).use { reader ->
            val head = ByteArray(1000)
            assertEquals(1000, reader.read(0, head, 0, 1000))
            assertArrayEquals(content("Бежит.mp4", 12_000_000).copyOf(1000), head)
        }

        // Пока то, что смотрят, само ждёт данных, запас уступает дорогу.
        var hungry = true
        val work = launch { engine.originals.warm(chat.chatId, videos[1], Int.MAX_VALUE) { while (hungry) delay(20) } }
        delay(400)
        val still = device.td.fetched.get()
        delay(200)
        assertEquals(still, device.td.fetched.get())
        hungry = false
        work.join()
        assertTrue(engine.originals.isHere(videos[1]))
        // Второй раз скачивать нечего.
        val done = device.td.fetched.get()
        engine.originals.warm(chat.chatId, videos[1], Int.MAX_VALUE) { }
        assertEquals(done, device.td.fetched.get())
    }
}
