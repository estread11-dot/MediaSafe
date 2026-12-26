package com.mediasafe.app

import com.mediasafe.app.work.BytesProblem
import com.mediasafe.app.fake.Fate
import com.mediasafe.app.fake.FakeChat
import com.mediasafe.app.storage.DeviceCipher
import com.mediasafe.app.storage.LockState
import com.mediasafe.app.storage.VaultSilentException
import com.mediasafe.app.storage.WorkCipher
import com.mediasafe.app.telegram.TdError
import com.mediasafe.app.telegram.long
import com.mediasafe.app.telegram.type
import com.mediasafe.app.vault.DocName
import com.mediasafe.app.vault.ItemType
import com.mediasafe.app.work.Draft
import com.mediasafe.app.work.Facts
import com.mediasafe.app.work.ImportJob
import com.mediasafe.app.work.NoRoomException
import com.mediasafe.app.work.Outbox
import com.mediasafe.app.work.PackResult
import com.mediasafe.app.work.Recordings
import com.mediasafe.app.work.Shipment
import com.mediasafe.app.work.Source
import com.mediasafe.app.work.Twin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Добавление файлов, когда нет места или связи, архив заперли или приложение исчезло посреди дела. */
class ImportTroubleTest : Lab() {
    private fun job(chat: FakeChat, name: String, size: Int = 200_000) = ImportJob(chat.chatId, BytesSource(name, content(name, size)), Draft(name), place = "$name/$size")

    /** После перезапуска файлы находятся по записи, а чего-то на месте уже нет. */
    private fun Device.findFiles() {
        engine.importer.finder = { place -> place.split('/').takeIf { it[0] != "Беда.jpg" }?.let { (name, size) -> BytesSource(name, content(name, size.toInt())) } }
    }

    private suspend fun done(device: Device) = until("все файлы обработаны") { device.engine.importer.view.value == null }

    @Test
    fun `о том, что не добавилось, сказано и после блокировки, и после перезапуска`() = runBlocking {
        val (device, chat) = newArchive()
        device.engine.importer.add(listOf(job(chat, "Лиса.jpg", 9_000_000), ImportJob(chat.chatId, BytesProblem("Беда.jpg"), Draft("Беда.jpg"), "Беда.jpg/1")))
        device.engine.lock.lock()
        done(device)
        sent(device)
        val report = device.engine.importer.report.value!!
        assertEquals(1 to listOf("Беда.jpg"), report.added to report.failed.map { it.first.draft.name })
        val ledger = File(device.folder, "import.bin")
        assertFalse("Беда" in ledger.readText())

        device.crash()
        device.start()
        device.findFiles()
        assertTrue(device.engine.lock.unlock(Device.PASSWORD))
        until("после перезапуска об этом сказано снова") { device.engine.importer.report.value != null }
        assertEquals(listOf("Беда.jpg"), device.engine.importer.report.value!!.failed.map { it.first.draft.name })
        device.engine.importer.reportSeen()
        assertNull(device.engine.importer.report.value)
        assertFalse(ledger.exists())
    }

    @Test
    fun `выбранное переживает смерть приложения`() = runBlocking {
        val (device, chat) = newArchive()
        device.engine.importer.add((0 until 6).map { job(chat, "Видео $it.mp4", 6_000_000) })
        until("шифрование идёт") { (device.engine.importer.view.value?.number ?: 0) >= 2 }
        device.crash()
        device.start()
        device.findFiles()
        assertTrue(device.engine.lock.unlock(Device.PASSWORD))
        until("добавились все шесть", seconds = 30) { device.engine.catalog.find(chat.chatId)?.items?.size == 6 && device.engine.importer.view.value == null }
        sent(device)
        // Две части и карточка на каждое видео, и ничего дважды.
        assertEquals(18, chat.messages.size)
        assertEquals(0 to 0, device.engine.importer.report.value!!.let { it.failed.size to it.known.size })
        assertArrayEquals(content("Видео 5.mp4", 6_000_000), device.read(chat, device.item(chat, "Видео 5.mp4")!!))
    }

    @Test
    fun `при полной памяти файлы ждут своей очереди`() = runBlocking {
        val (device, chat) = newArchive()
        var room = Long.MAX_VALUE
        device.engine.packer.freeSpace = { room }
        cloud.online = false
        device.td.setOnline(false)
        packed(device, chat, "Лиса.jpg")
        room = 1_000_000
        device.engine.importer.add(listOf(job(chat, "Пёс.jpg"), job(chat, "Кот.jpg")))
        until("файлы ждут места") { device.engine.importer.view.value?.let { it.waiting && it.number == 1 } == true }
        room = Long.MAX_VALUE
        cloud.online = true
        device.td.setOnline(true)
        done(device)
        sent(device)
        assertEquals(2 to 0, device.engine.importer.report.value!!.let { it.added to it.failed.size })

        // Очередь пуста, ждать нечего: теперь об этом надо сказать.
        device.engine.importer.reportSeen()
        room = 1_000_000
        device.engine.importer.add(listOf(job(chat, "Ёж.jpg")))
        done(device)
        assertTrue(device.engine.importer.report.value!!.failed.single().second is NoRoomException)
    }

    @Test
    fun `повторы узнаются и в запертом архиве`() = runBlocking {
        val (device, chat) = newArchive()
        packed(device, chat, "Лиса.jpg")
        sent(device)
        device.engine.importer.add(listOf(job(chat, "Видео.mp4", 9_000_000), job(chat, "Лиса.jpg"), job(chat, "Видео.mp4", 9_000_000)))
        device.engine.lock.lock()
        done(device)
        sent(device)
        val report = device.engine.importer.report.value!!
        assertEquals(Triple(1, 2, true), Triple(report.added, report.known.size, report.known.all { it.second.sure }))
        device.engine.lock.unlock(Device.PASSWORD)
        until("материалов два") { device.engine.catalog.find(chat.chatId)?.items?.size == 2 }
    }

    @Test
    fun `повтор называется, только если оригинал и правда в группе`() = runBlocking {
        val (device, chat) = newArchive()
        val fox = packed(device, chat, "Лиса.jpg")
        sent(device)
        suspend fun again() = device.pack(chat, "ещё раз", content("Лиса.jpg", 200_000))

        cloud.online = false
        device.td.setOnline(false)
        until("связи нет") { !device.engine.account.online.value }
        assertEquals(PackResult.Duplicate(Twin(fox.id, sure = false)), again())
        cloud.online = true
        device.td.setOnline(true)
        until("связь есть") { device.engine.account.online.value }
        assertEquals(PackResult.Duplicate(Twin(fox.id, sure = true)), again())

        // Сам файл стёрли из группы руками, а карточка осталась. Каталог об этом ещё не знает.
        cloud.delete(chat, chat.messages.first { it.name == DocName.data(fox.id, 0).toString() }.id)
        assertTrue(again() is PackResult.Packed)
    }

    @Test
    fun `оборванный облаком файл не принимается за целый`() = runBlocking {
        val (device, chat) = newArchive()
        val opened = AtomicInteger()
        class Torn(val lengths: List<Int>) : Source {
            override val name = "Файл.bin"
            override val size = 100_000L
            override fun open() = content(name, 100_000).copyOf(lengths[opened.getAndIncrement() % lengths.size]).inputStream()
        }
        val key = device.engine.lock.lease()!!
        val whole = device.engine.packer.pack(key, chat.chatId, Torn(listOf(40_000, 100_000)), Facts(), Draft("целый"), device.engine.twins.remember()) as PackResult.Packed
        assertArrayEquals(content("Файл.bin", 100_000), device.read(chat, whole.item))
        opened.set(0)
        try {
            device.engine.packer.pack(key, chat.chatId, Torn(listOf(10, 20, 30, 40, 50)), Facts(), Draft("обрывок"), device.engine.twins.remember())
            fail("обрывок попал в архив")
        } catch (e: IOException) {
            assertEquals("cut", e.message)
        }
        key.erase()
    }
}

/** Замок и каталог, когда всё происходит одновременно. */
class LockTroubleTest : Lab() {
    @Test
    fun `запереться можно и тогда, когда записать ничего нельзя`() = runBlocking {
        val (device, chat) = newArchive()
        packed(device, chat, "Лиса.jpg")
        sent(device)
        // На месте временного файла лежит папка: запись каталога не удастся.
        val block = File(device.folder, "catalog.bin.new").apply { mkdirs() }
        File(block, "x").writeText("")
        device.engine.lock.lock()
        until("каталог забыт") { device.engine.catalog.state.value == null }
        block.deleteRecursively()
        assertTrue(device.engine.lock.unlock(Device.PASSWORD))
        until("материал снова виден") { device.item(chat, "Лиса.jpg") != null }
    }

    @Test
    fun `блокировка посреди чтения не оставляет дыр`() = runBlocking {
        val (first, chat) = newArchive()
        repeat(230) { first.engine.addCategory(chat.chatId, "Категория $it") }
        until("всё отправлено", seconds = 60) { first.engine.outbox.items.isEmpty() }
        val phone = second(first.engine.lock.export("п"), "п")
        val locked = AtomicInteger()
        phone.td.override = { request ->
            if (request.type == "searchChatMessages" && request.long("from_message_id") != 0L && locked.compareAndSet(0, 1)) {
                phone.engine.lock.lock()
                // Каталог закрывается не сразу, и страница должна прийти уже после этого.
                while (phone.engine.catalog.state.value != null) Thread.sleep(5)
                assertTrue(phone.engine.lock.unlock(Device.PASSWORD))
                while (phone.engine.catalog.state.value == null) Thread.sleep(5)
            }
            null
        }
        phone.connect(chat)
        until("прочитано всё до последней карточки", seconds = 60) { locked.get() == 1 && phone.engine.catalog.find(chat.chatId)?.let { it.isComplete && it.categories.size == 230 } == true }
    }

    @Test
    fun `удалённое на другом устройстве, пока архив был заперт, исчезает сразу`() = runBlocking {
        val (first, chat) = newArchive()
        val fox = packed(first, chat, "Лиса.jpg")
        packed(first, chat, "Пёс.jpg")
        sent(first)
        val phone = second(first.engine.lock.export("п"), "п")
        phone.connect(chat)
        until("телефон видит оба") { phone.archive(chat).items.size == 2 }
        phone.engine.lock.lock()
        until("каталог забыт") { phone.engine.catalog.state.value == null }
        first.engine.erase(chat.chatId, fox)
        // Связь пропала, и спросить у самой группы уже не получится.
        cloud.online = false
        phone.td.setOnline(false)
        until("связи нет") { !phone.engine.account.online.value }
        phone.engine.lock.unlock(Device.PASSWORD)
        until("остался один") { phone.engine.catalog.find(chat.chatId)?.items?.values?.map { it.card.name } == listOf("Пёс.jpg") }
        cloud.online = true
    }

    /** Хранилище, которое молчит, пока ему не разрешат ответить. */
    private class Moody : DeviceCipher {
        @Volatile
        var silent = false

        @Volatile
        var lost = false
        private fun check() {
            if (silent) throw VaultSilentException(IllegalStateException())
        }

        override fun protect(data: ByteArray) = data.reversedArray().also { check() }
        override fun unprotect(data: ByteArray) = check().let { if (lost) null else data.reversedArray() }
    }

    @Test
    fun `молчание защищённого хранилища ничего не портит`() {
        val vault = Moody()
        val file = File(home, "device.bin")
        val secret = "очередь".toByteArray()
        val sealed = WorkCipher(file, vault).protect(secret)
        assertFalse("очередь" in String(sealed))
        assertArrayEquals(secret, WorkCipher(file, vault).unprotect(sealed))

        // Хранилище не отвечает при запуске: отправки на месте, просто их пока не прочитать.
        val queue = File(home, "queue")
        Outbox(queue, WorkCipher(file, vault)).run {
            draft("a")
            accept(Shipment("a", 1, 1, emptyList()))
        }
        vault.silent = true
        val outbox = Outbox(queue, WorkCipher(file, vault))
        assertTrue(outbox.items.isEmpty())
        vault.silent = false
        outbox.reread()
        assertEquals(listOf("a"), outbox.items.map { it.id })
        assertArrayEquals(secret, WorkCipher(file, vault).unprotect(sealed))

        // Ключ пропал совсем: прежнее не прочитать, но новое работает.
        vault.lost = true
        val fresh = WorkCipher(file, vault)
        assertNull(fresh.unprotect(sealed))
        assertArrayEquals(secret, fresh.unprotect(fresh.protect(secret)))
    }
}

/** Удаление, просмотр, сами группы и только что снятое. */
class GroupTroubleTest : Lab() {
    @Test
    fun `удалённый материал не возвращается с запоздалой правкой`() = runBlocking {
        val (device, chat) = newArchive()
        val fox = packed(device, chat, "Лиса.jpg")
        sent(device)
        cloud.fateOf = { Fate.StopAt(100) }
        device.engine.edit(chat.chatId, fox.id) { it.copy(comment = "у реки") }
        device.engine.edit(chat.chatId, fox.id) { it.copy(comment = "у озера") }
        assertEquals(2, device.engine.outbox.items.size)
        cloud.fateOf = { Fate.Arrive }
        device.engine.erase(chat.chatId, fox)
        until("в группе ничего не осталось") { chat.messages.isEmpty() && device.engine.outbox.items.isEmpty() }
        delay(300)
        assertTrue(chat.messages.isEmpty() && device.archive(chat).items.isEmpty())
    }

    @Test
    fun `файл, удалённый в самый миг отправки, не остаётся в группе`() = runBlocking {
        val (device, chat) = newArchive()
        val fox = packed(device, chat, "Лиса.jpg")
        sent(device)
        val queue = File(device.folder, "queue")
        val deleting = CountDownLatch(1)
        val accepted = CountDownLatch(1)
        device.td.override = { request ->
            if (request.type == "deleteMessages" && deleting.count > 0) {
                deleting.countDown()
                accepted.await(10, TimeUnit.SECONDS)
            }
            if (request.type != "sendMessage") null else {
                // Удаление уже началось. Сервер принимает правку, но ответить приложению ещё не успел, а файл
                // правки тем временем стёрт вместе с материалом.
                deleting.await(10, TimeUnit.SECONDS)
                device.td.handle(request).also {
                    while (chat.messages.size < 3) Thread.sleep(2)
                    accepted.countDown()
                    while (queue.list().orEmpty().isNotEmpty()) Thread.sleep(2)
                }
            }
        }
        device.engine.edit(chat.chatId, fox.id) { it.copy(comment = "у реки") }
        device.engine.erase(chat.chatId, fox)
        until("в группе ничего не осталось") { chat.messages.isEmpty() }
    }

    @Test
    fun `правка без связи не возвращает удалённое на другом устройстве`() = runBlocking {
        val (first, chat) = newArchive()
        val fox = packed(first, chat, "Лиса.jpg")
        sent(first)
        val phone = second(first.engine.lock.export("п"), "п")
        phone.connect(chat)
        until("второй телефон видит лису") { phone.item(chat, "Лиса.jpg") != null }
        // Правка второго стоит в очереди, а первый тем временем удаляет материал.
        cloud.fateOf = { Fate.StopAt(100) }
        phone.engine.edit(chat.chatId, fox.id) { it.copy(comment = "у реки") }
        first.engine.erase(chat.chatId, fox)
        until("правка отброшена вместе с материалом") { phone.engine.outbox.items.isEmpty() && phone.archive(chat).items.isEmpty() }
        delay(300)
        assertTrue(chat.messages.isEmpty())
    }

    @Test
    fun `карточка, которая ещё читается, не возвращает удалённое`() = runBlocking {
        val (first, chat) = newArchive()
        val fox = packed(first, chat, "Лиса.jpg")
        sent(first)
        val phone = second(first.engine.lock.export("п"), "п")
        phone.connect(chat)
        until("второй телефон видит лису") { phone.item(chat, "Лиса.jpg") != null }
        val reading = CountDownLatch(1)
        val erased = CountDownLatch(1)
        phone.td.override = { request ->
            if (request.type != "readFilePart" || erased.count == 0L) null else phone.td.handle(request).also {
                reading.countDown()
                erased.await(10, TimeUnit.SECONDS)
            }
        }
        // Первый исправляет, а второй в эту секунду читает правку и удаляет материал.
        first.engine.edit(chat.chatId, fox.id) { it.copy(comment = "у реки") }
        assertTrue(reading.await(10, TimeUnit.SECONDS))
        phone.engine.erase(chat.chatId, fox)
        erased.countDown()
        until("в группе ничего не осталось") { chat.messages.isEmpty() }
        until("на первом телефоне тоже") { first.archive(chat).items.isEmpty() }
        assertTrue(phone.archive(chat).items.isEmpty())
    }

    @Test
    fun `правка, дошедшая посреди удаления, тоже стирается`() = runBlocking {
        val (device, chat) = newArchive()
        val fox = packed(device, chat, "Лиса.jpg")
        sent(device)
        cloud.bytesPerSecond = 20_000
        device.engine.edit(chat.chatId, fox.id) { it.copy(comment = "у реки") }
        device.td.override = { request ->
            // Удаление уже началось, а правка как раз дошла.
            if (request.type == "deleteMessages") while (device.engine.outbox.items.isNotEmpty()) Thread.sleep(5)
            null
        }
        device.engine.erase(chat.chatId, fox)
        assertTrue(chat.messages.isEmpty() && device.archive(chat).files.isEmpty())
    }

    @Test
    fun `удаление недогруженного видео ничего не оставляет в группе`() = runBlocking {
        val (device, chat) = newArchive()
        cloud.fateOf = { if (it.endsWith("-2.msd")) Fate.StopAt(1000) else Fate.Arrive }
        val video = packed(device, chat, "Видео.mp4", 10_000_000)
        until("две части ушли, третья застряла") { chat.messages.size == 2 && device.engine.uploader.view.value.done > 6_000_000 }
        device.engine.erase(chat.chatId, video)
        assertTrue(chat.messages.isEmpty() && device.archive(chat).items.isEmpty())
        // Застрявшая часть не должна занимать очередь: следующий материал уходит.
        packed(device, chat, "Лиса.jpg")
        until("лиса ушла") { chat.messages.size == 2 }
        assertTrue(chat.messages.none { it.name.startsWith(video.id) })
    }

    @Test
    fun `просмотр и сохранение одного видео не мешают друг другу`() = runBlocking {
        val (device, chat) = newArchive()
        val video = packed(device, chat, "Видео.mp4", 6_000_000)
        sent(device)
        device.engine.cache.clear()
        cloud.downloadMillis = 15
        val saving = async(Dispatchers.IO) { device.read(chat, video) }
        device.engine.originals.open(chat.chatId, video).use { viewer ->
            val piece = ByteArray(1000)
            for (place in listOf(5_000_000, 100, 3_500_000, 2_000_000)) {
                var done = 0
                while (done < piece.size) done += viewer.read(place + done.toLong(), piece, done, piece.size - done)
                assertArrayEquals(content("Видео.mp4", 6_000_000).copyOfRange(place, place + 1000), piece)
            }
        }
        assertArrayEquals(content("Видео.mp4", 6_000_000), saving.await())
    }

    @Test
    fun `об автоудалении известно сразу, а в своей новой группе его нет`() = runBlocking {
        val device = newDevice()
        device.engine.lock.create(Device.PASSWORD)
        until("каталог открыт") { device.engine.catalog.state.value != null }
        cloud.addChat("Исчезающая").autoDelete = 604_800
        assertEquals(listOf(604_800), device.engine.chats.list().map { it.autoDelete })
        // Автоудаление включено сразу для всех новых групп.
        cloud.autoDeleteForNew = 86_400
        val info = device.engine.chats.create("Архив", false)
        val chat = cloud.chats.first { it.title == "Архив" }
        assertEquals(0 to 0, info.autoDelete to chat.autoDelete)
        device.engine.connect(info)
        // Его включили позже, с другого устройства.
        val other = newDevice("другой телефон")
        other.engine.chats.find(chat.chatId)
        other.td.send(0, """{"@type":"setChatMessageAutoDeleteTime","chat_id":${chat.chatId},"message_auto_delete_time":86400}""")
        until("приложение знает") { device.engine.places.value[chat.chatId]?.autoDelete == 86_400 }
    }

    @Test
    fun `снимок цел, даже если приложение умерло в миг отправки`() = runBlocking {
        val (device, chat) = newArchive()
        val key = device.engine.lock.lease()!!
        device.engine.drafts.add(key, BytesSource("Снимок.jpg", content("Снимок.jpg", 90_000)), Device.facts("a.jpg"))
        val place = File(device.folder, "drafts").listFiles()!!.single()
        // Карточка для отправки и запись о ней уже легли в папку снимка, а переехать в очередь она не успела.
        val card = place.listFiles()!!.first { it.name.endsWith(DocName.CARD_KIND) }
        File(place, "job.bin").writeText("обрывок")
        device.crash()
        device.start()
        device.engine.lock.unlock(Device.PASSWORD)
        until("снимок на месте") { device.engine.drafts.state.value.size == 1 }
        assertTrue(card.exists())
        device.engine.drafts.send(device.engine.drafts.state.value, chat.chatId, "", "")
        sent(device)
        assertArrayEquals(content("Снимок.jpg", 90_000), device.read(chat, device.item(chat, "Снимок.jpg")!!))
        assertTrue(File(device.folder, "drafts").list().orEmpty().isEmpty())
    }

    @Test
    fun `записанное видео дожидается и места, и перезапуска`() = runBlocking {
        val (device, _) = newArchive()
        val key = device.engine.lock.lease()!!
        val folder = File(home, "scratch")
        fun recordings() = Recordings(folder, device.engine.drafts) { Facts(ItemType.VIDEO, "video/mp4") }
        val video = content("Видео.mp4", 700_000)
        val before = recordings()
        val torn = before.begin().also { it.write(0, video, 1000) }
        before.begin().let { scratch ->
            // Камера пишет не подряд и возвращается к началу.
            scratch.write(300_000, video.copyOfRange(300_000, 700_000), 400_000)
            scratch.write(0, video, 300_000)
            before.keep(key, scratch, "Видео.mp4")
        }
        assertTrue(folder.listFiles()!!.none { "ОТКРЫТЫЕ" in it.readText() || "Видео" in it.readText() })
        device.engine.packer.freeSpace = { 1000 }
        try {
            before.settle(key)
            fail("места нет")
        } catch (_: IOException) {
        }
        assertEquals(1 to 0, before.left.value to device.engine.drafts.state.value.size)

        // Приложение перезапустили, место появилось.
        torn.close()
        device.engine.packer.freeSpace = { Long.MAX_VALUE }
        val after = recordings()
        assertFalse("недописанное стёрто", torn.file.exists())
        assertEquals(1, after.left.value)
        after.settle(key)
        after.settle(key)
        val draft = device.engine.drafts.state.value.single()
        assertEquals("Видео.mp4" to 700_000L, draft.item.name to draft.item.size)
        assertArrayEquals(video, device.engine.drafts.reader(draft.item).use { it.readAll() })
        assertEquals(0 to 0, after.left.value to folder.list().orEmpty().size)
        key.erase()
    }

    @Test
    fun `удалить без связи нельзя, и материал остаётся целым`() {
        runBlocking {
            val (device, chat) = newArchive()
            val fox = packed(device, chat, "Лиса.jpg")
            sent(device)
            cloud.online = false
            device.td.setOnline(false)
            until("связи нет") { !device.engine.account.online.value }
            assertThrows(TdError::class.java) { runBlocking { device.engine.erase(chat.chatId, fox) } }
            assertEquals(2 to LockState.OPEN, chat.messages.size to device.engine.lock.state.value)
            assertEquals(fox.id, device.item(chat, "Лиса.jpg")?.id)
        }
    }
}
