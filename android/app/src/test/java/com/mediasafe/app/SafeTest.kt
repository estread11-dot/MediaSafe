package com.mediasafe.app

import com.mediasafe.app.crypto.SealBrokenException
import com.mediasafe.app.crypto.Sealed
import com.mediasafe.app.fake.FakeCloud
import com.mediasafe.app.fake.Fate
import com.mediasafe.app.storage.ArchiveLock
import com.mediasafe.app.storage.LockState
import com.mediasafe.app.telegram.bool
import com.mediasafe.app.telegram.long
import com.mediasafe.app.telegram.obj
import com.mediasafe.app.telegram.type
import com.mediasafe.app.vault.DocName
import com.mediasafe.app.vault.ItemCard
import com.mediasafe.app.vault.ItemType
import com.mediasafe.app.work.BytesProblem
import com.mediasafe.app.work.Draft
import com.mediasafe.app.work.Facts
import com.mediasafe.app.work.ImportJob
import com.mediasafe.app.work.PackResult
import com.mediasafe.app.work.UploadView
import com.mediasafe.app.work.Twin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.time.OffsetDateTime

/** Проверки из задания, которые можно сделать без настоящего аккаунта. */
class SecrecyTest : Lab() {
    /** Всё, что не должно встретиться ни на сервере, ни в памяти телефона. */
    private val secrets = listOf("СОВЕРШЕННО ОТКРЫТЫЕ", "ОТКРЫТАЯ МИНИАТЮРА", "Лиса у реки", "тайное место", "Лисы", "image/jpeg")

    private fun nothingOpenIn(folder: File) = folder.walk().filter { it.isFile }.forEach { file ->
        val text = String(file.readBytes(), Charsets.ISO_8859_1)
        for (secret in secrets) assertFalse("«$secret» лежит открыто в ${file.name}", String(secret.toByteArray(), Charsets.ISO_8859_1) in text)
    }

    @Test
    fun `в Telegram уходит только шифр со случайными именами`() = runBlocking {
        val (device, chat) = newArchive()
        val category = device.engine.addCategory(chat.chatId, "Лисы")
        packed(device, chat, "Лиса у реки.jpg", category = category, comment = "тайное место")
        sent(device)
        assertEquals(3, chat.messages.size)
        chat.messages.forEach { assertNotNull(it.name, DocName.parse(it.name)) }
        // Карточка с названием уходит последней: раз она есть, есть и оригинал.
        assertTrue(DocName.parse(chat.messages.last().name)!!.isCard)
        nothingOpenIn(File(home, "server"))
        for (request in device.td.requestsOf("sendMessage")) {
            val content = request.obj("input_message_content")!!
            assertEquals("inputMessageDocument", content.type)
            assertTrue(content.obj("document")!!.bool("disable_content_type_detection"))
            assertNull(content.obj("document")!!.obj("thumbnail"))
            assertNull(content.obj("caption"))
        }
    }

    @Test
    fun `в памяти телефона ничего открытого не остаётся`() = runBlocking {
        val (device, chat) = newArchive()
        cloud.fateOf = { Fate.StopAt(1000) }
        val item = packed(device, chat, "Лиса у реки.mp4", 7_000_000, comment = "тайное место")
        until("отправка началась") { cloud.parts.isNotEmpty() }
        nothingOpenIn(device.folder)
        assertArrayEquals(content("Лиса у реки.mp4", 7_000_000), device.read(chat, item))
        // Снимок, который ещё не отправили, тоже зашифрован.
        val key = device.engine.lock.lease()!!
        device.engine.drafts.add(key, BytesSource("Лиса у реки.jpg", content("Лиса у реки.jpg", 50_000)), Device.facts("a.jpg"))
        device.engine.catalog.save()
        device.engine.lock.lock()
        until("каталог забыт") { device.engine.catalog.state.value == null }
        nothingOpenIn(device.folder)
    }

    @Test
    fun `запертый архив ничего не помнит, но отправка идёт`() = runBlocking {
        val (device, chat) = newArchive()
        cloud.fateOf = { Fate.StopAt(1000) }
        val item = packed(device, chat, "Лиса у реки.jpg")
        device.engine.lock.lock()
        until("каталог забыт") { device.engine.catalog.state.value == null }
        assertThrows(IOException::class.java) { device.engine.originals.open(chat.chatId, item) }
        device.crash()

        // После перезапуска архив заперт, а очередь всё равно уходит: ключи ей не нужны.
        cloud.fateOf = { Fate.Arrive }
        device.start()
        sent(device)
        assertEquals(LockState.LOCKED to 2, device.engine.lock.state.value to chat.messages.size)
        assertFalse(device.engine.lock.unlock("чужой пароль"))
        assertNull(device.engine.catalog.state.value)
        assertTrue(device.engine.lock.unlock(Device.PASSWORD))
        until("приложение узнало, что всё отправлено") { device.engine.catalog.find(chat.chatId)?.hasOriginal(item) == true }
        assertArrayEquals(content("Лиса у реки.jpg", 200_000), device.read(chat, item))
    }
}

/** Второе устройство с ключом восстановления. */
class SecondDeviceTest : Lab() {
    @Test
    fun `каталог восстанавливается, оригиналы открываются`() = runBlocking {
        val (first, chat) = newArchive()
        val category = first.engine.addCategory(chat.chatId, "Лисы")
        packed(first, chat, "Лиса у реки.jpg", category = category, comment = "у моста")
        packed(first, chat, "Длинное видео.mp4", 7_000_000)
        repeat(12) { packed(first, chat, "Документ $it.txt", 3000 + it) }
        sent(first)
        val phone = second(first.engine.lock.export("пароль для переноса"), "пароль для переноса")
        phone.connect(chat)
        until("каталог восстановлен") { phone.archive(chat).run { items.size == 14 && categories.size == 1 } }
        // Для каталога хватает карточек: сами материалы пока не скачаны.
        assertTrue(phone.td.fetched.get() < 1_600_000)
        val fox = phone.item(chat, "Лиса у реки.jpg")!!
        assertEquals("у моста" to "Лисы", fox.comment to phone.archive(chat).categories.getValue(fox.category).card.name)
        assertArrayEquals(Device.THUMB, phone.engine.synchronizer.thumbOf(chat.chatId, phone.archive(chat).items.getValue(fox.id).file))
        assertArrayEquals(content("Лиса у реки.jpg", 200_000), phone.read(chat, fox))
        assertArrayEquals(content("Длинное видео.mp4", 7_000_000), phone.read(chat, phone.item(chat, "Длинное видео.mp4")!!))
    }

    @Test
    fun `чужим ключом ничего не открыть`() = runBlocking {
        val (first, chat) = newArchive()
        packed(first, chat, "Лиса у реки.jpg")
        sent(first)
        val stranger = newDevice("чужой")
        stranger.engine.lock.create("совсем другой архив")
        until("каталог открыт") { stranger.engine.catalog.state.value != null }
        stranger.connect(chat)
        until("карточка не открылась") { stranger.engine.synchronizer.unreadable == 1 }
        assertTrue(stranger.archive(chat).items.isEmpty())
        val wrong = newDevice("с неверным паролем")
        assertFalse(wrong.engine.lock.import(first.engine.lock.export("верный"), "неверный", Device.PASSWORD))
        assertEquals(LockState.EMPTY, wrong.engine.lock.state.value)
    }

    @Test
    fun `сообщение уходит шифром и читается на другом устройстве`() = runBlocking {
        val (device, chat) = newArchive()
        val foxes = device.engine.addCategory(chat.chatId, "Лисы")
        val text = "Код от калитки совершенно секретный"
        val note = device.engine.write(chat.chatId, foxes, text).single()
        // Одинаковые сообщения не повторы: оба дойдут.
        device.engine.write(chat.chatId, "", "да")
        device.engine.write(chat.chatId, "", "да")
        sent(device)
        for (folder in listOf(File(home, "server"), device.folder)) folder.walk().filter { it.isFile }.forEach { file ->
            assertFalse(file.name, String(text.toByteArray(), Charsets.ISO_8859_1) in String(file.readBytes(), Charsets.ISO_8859_1))
        }
        val other = second(device.engine.lock.export(Device.PASSWORD), Device.PASSWORD)
        other.connect(chat)
        until("сообщения на втором устройстве") { other.archive(chat).items.size == 3 }
        val read = other.archive(chat).items.getValue(note.id).card
        assertEquals(listOf(text, foxes, true, ItemCard.NOTE_NAME, ItemType.FILE), listOf(read.comment, read.category, read.isNote, read.name, read.type))
        // Внутри лежит тот же текст: его прочитает и программа, которая о сообщениях ещё не знает.
        assertEquals(text, String(other.read(chat, read)))
        // Исправленное остаётся сообщением.
        other.engine.edit(chat.chatId, note.id) { it.copy(comment = "Код сменили") }
        until("правка дошла") { device.archive(chat).items.getValue(note.id).card.comment == "Код сменили" }
        assertTrue(device.archive(chat).items.getValue(note.id).card.isNote)
    }

    @Test
    fun `длинный текст делится, а черновик ждёт за замком`() = runBlocking {
        assertEquals(emptyList<String>(), ItemCard.partsOf(""))
        // Лисёнок занимает две буквы и стоит как раз на границе.
        assertEquals(listOf("ы".repeat(4095), "🦊хвост"), ItemCard.partsOf("ы".repeat(4095) + "🦊хвост"))
        val (device, chat) = newArchive()
        assertEquals(listOf(4096, 904), device.engine.write(chat.chatId, "", "ы".repeat(5000)).map { it.comment.length })

        val texts = mapOf("${chat.chatId}/" to "Недописанное совершенно секретное", "${chat.chatId}/лисы" to "другое")
        device.engine.typed.save(texts)
        val file = File(device.folder, "typed.bin")
        assertFalse(String("секретное".toByteArray(), Charsets.ISO_8859_1) in String(file.readBytes(), Charsets.ISO_8859_1))
        assertEquals(texts, device.engine.typed.load())
        device.engine.lock.lock()
        assertEquals(emptyMap<String, String>(), device.engine.typed.load())
        // Запертый архив черновик не стирает.
        device.engine.typed.save(emptyMap())
        assertTrue(device.engine.lock.unlock(Device.PASSWORD))
        assertEquals(texts, device.engine.typed.load())
        device.engine.typed.save(emptyMap())
        assertFalse(file.exists())
    }

    @Test
    fun `правки, новое и удалённое видны на другом устройстве`() = runBlocking {
        val (first, chat) = newArchive()
        val item = packed(first, chat, "Лиса.jpg")
        sent(first)
        val phone = second(first.engine.lock.export("п"), "п")
        phone.connect(chat)
        until("материал виден") { phone.item(chat, "Лиса.jpg") != null }
        packed(phone, chat, "Снимок с телефона.jpg")
        until("новое видно на первом") { first.item(chat, "Снимок с телефона.jpg") != null }
        first.engine.edit(chat.chatId, item.id) { it.copy(name = "Рыжая лиса.jpg", comment = "новый комментарий") }
        until("правка видна") { phone.item(chat, "Рыжая лиса.jpg")?.let { it.comment == "новый комментарий" && it.rev == 2 } == true }
        assertArrayEquals(Device.THUMB, phone.engine.synchronizer.thumbOf(chat.chatId, phone.archive(chat).items.getValue(item.id).file))
        first.engine.erase(chat.chatId, first.item(chat, "Рыжая лиса.jpg")!!)
        until("удаление видно") { phone.archive(chat).items.size == 1 }
        // От удалённого не осталось ни оригинала, ни карточек с прежними названиями.
        assertEquals(2, chat.messages.size)
    }

    @Test
    fun `удалённое, пока приложение было закрыто, исчезает`() = runBlocking {
        val (device, chat) = newArchive()
        packed(device, chat, "Лиса.jpg")
        packed(device, chat, "Волк.jpg")
        sent(device)
        until("всё учтено") { device.archive(chat).files.size == 4 }
        device.engine.catalog.save()
        device.crash()
        chat.messages.take(2).forEach { cloud.delete(chat, it.id) }
        device.start()
        device.engine.options.update { it.copy(checkedAt = 0) }
        device.engine.lock.unlock(Device.PASSWORD)
        until("удалённое исчезло") { device.engine.catalog.find(chat.chatId)?.items?.size == 1 }
        assertNotNull(device.item(chat, "Волк.jpg"))
    }
}

/** Обрывы связи и сбои: ничего не теряется и не раздваивается. */
class DeliveryTest : Lab() {
    @Test
    fun `после потерянного ответа файл находится и второй раз не уходит`() = runBlocking {
        val (device, chat) = newArchive()
        cloud.fateOf = { Fate.LoseAnswer }
        packed(device, chat, "Лиса.jpg")
        until("оригинал дошёл, ответ потерялся") { chat.messages.size == 1 }
        device.crash()
        cloud.fateOf = { Fate.Arrive }
        device.start()
        sent(device)
        assertEquals(2, chat.messages.size)
        assertEquals(2, chat.messages.map { it.name }.distinct().size)
    }

    @Test
    fun `оборванная загрузка продолжается с того же места`() = runBlocking {
        val (device, chat) = newArchive()
        cloud.fateOf = { Fate.StopAt(150_000) }
        packed(device, chat, "Лиса.mp4", 400_000)
        until("часть файла на сервере") { 150_000L in cloud.parts.values }
        device.crash()
        cloud.fateOf = { Fate.Arrive }
        device.start()
        device.engine.lock.unlock(Device.PASSWORD)
        sent(device)
        until("каталог открыт") { device.item(chat, "Лиса.mp4") != null }
        assertArrayEquals(content("Лиса.mp4", 400_000), device.read(chat, device.item(chat, "Лиса.mp4")!!))
        assertEquals(2, chat.messages.size)
    }

    @Test
    fun `без интернета всё ждёт, а потом уходит`() = runBlocking {
        val (device, chat) = newArchive()
        cloud.online = false
        device.td.setOnline(false)
        repeat(5) { packed(device, chat, "Снимок $it.jpg") }
        until("видно, что связи нет") { device.engine.uploader.view.value.phase == UploadView.Phase.OFFLINE }
        assertTrue(chat.messages.isEmpty())
        assertArrayEquals(content("Снимок 3.jpg", 200_000), device.read(chat, device.item(chat, "Снимок 3.jpg")!!))
        cloud.online = true
        device.td.setOnline(true)
        sent(device)
        assertEquals(10, chat.messages.size)
    }

    @Test
    fun `отказы и просьбы подождать ничего не теряют`() = runBlocking {
        val (device, chat) = newArchive()
        var tries = 0
        cloud.fateOf = {
            when (++tries) {
                1 -> Fate.Refuse(429, "Too Many Requests: retry after 5", 5.0)
                2 -> Fate.Refuse(500, "Internal")
                3 -> Fate.Cut(100)
                else -> Fate.Arrive
            }
        }
        val item = packed(device, chat, "Лиса.jpg")
        until("сервер сохранил файл не целиком") { tries == 3 && device.engine.uploader.refused.value.isNotEmpty() }
        assertEquals(1, device.engine.outbox.items.size)
        cloud.delete(chat, chat.messages[0].id)
        device.engine.uploader.retry()
        sent(device)
        assertArrayEquals(content("Лиса.jpg", 200_000), device.read(chat, item))
    }

    @Test
    fun `одинаковый файл второй раз не добавляется, а брошенное не оставляет следов`() = runBlocking {
        val (device, chat) = newArchive()
        packed(device, chat, "Лиса.jpg")
        val twin = device.pack(chat, "копия.jpg", content("Лиса.jpg", 200_000)) as PackResult.Duplicate
        assertEquals(Twin(device.item(chat, "Лиса.jpg")!!.id, sure = true), twin.twin)
        sent(device)
        assertEquals(2, chat.messages.size)
        assertEquals(emptyList<String>(), File(device.folder, "queue").list().orEmpty().toList())
        // Один файл из трёх не читается: остальные от этого не страдают, а причина названа.
        device.engine.importer.add(listOf("Волк.jpg", "Беда.jpg", "Заяц.jpg").map { name ->
            ImportJob(chat.chatId, if (name == "Беда.jpg") BytesProblem(name) else BytesSource(name, content(name, 9000)), Draft(name))
        })
        until("всё обработано") { device.engine.importer.report.value != null }
        val summary = device.engine.importer.report.value!!
        assertEquals(2 to listOf("Беда.jpg"), summary.added to summary.failed.map { it.first.draft.name })
        assertFalse(File(device.folder, "errors.log").let { it.exists() && "Беда" in it.readText() })
    }

    @Test
    fun `если система ошиблась в размере, файл всё равно цел`() = runBlocking {
        val (device, chat) = newArchive()
        val key = device.engine.lock.lease()!!
        for ((claimed, size) in listOf(-1L to 7_000_000, 100L to 6_500_000, 9_000_000L to 10, 0L to 0)) {
            val name = "Файл $size.bin"
            val item = (device.engine.packer.pack(key, chat.chatId, BytesSource(name, content(name, size), claimed), Facts(), Draft(name), device.engine.twins.remember()) as PackResult.Packed).item
            assertEquals(size.toLong() to maxOf(1, (size + 2_999_999) / 3_000_000), item.size to item.parts)
            assertArrayEquals(content(name, size), device.read(chat, item))
        }
        sent(device)
    }
}

/** Просмотр с перемоткой и кеш. */
class ViewingTest : Lab() {
    /** Телефон, который сам ничего не отправлял: всё ему придётся брать из Telegram. */
    private suspend fun viewer(name: String, size: Int) = newArchive().let { (first, chat) ->
        packed(first, chat, name, size)
        sent(first)
        val phone = second(first.engine.lock.export("п"), "п")
        phone.connect(chat)
        until("каталог") { phone.item(chat, name) != null }
        Triple(phone, chat, phone.item(chat, name)!!)
    }

    @Test
    fun `скачиваются только нужные куски`() = runBlocking {
        val (phone, chat, item) = viewer("Видео.mp4", 24_000_000)
        val before = phone.td.fetched.get()
        phone.engine.originals.open(chat.chatId, item).use { reader ->
            assertEquals(24_000_000L, reader.length)
            val part = ByteArray(1000)
            var done = 0
            while (done < part.size) done += reader.read(20_000_000L + done, part, done, part.size - done)
            assertArrayEquals(content("Видео.mp4", 24_000_000).copyOfRange(20_000_000, 20_001_000), part)
            delay(300)
        }
        // Заголовок части, сам кусок и три куска впрок, а не все двадцать четыре.
        assertTrue(phone.td.fetched.get() - before in 1..6L * Sealed.SEGMENT)
    }

    @Test
    fun `второй раз всё берётся из зашифрованной копии без интернета`() = runBlocking {
        val (phone, chat, item) = viewer("Видео.mp4", 5_000_000)
        assertArrayEquals(content("Видео.mp4", 5_000_000), phone.read(chat, item))
        cloud.online = false
        phone.td.setOnline(false)
        assertArrayEquals(content("Видео.mp4", 5_000_000), phone.read(chat, item))
        val messages = chat.messages.size
        phone.engine.cache.clear()
        assertEquals(0L, phone.engine.cache.size())
        cloud.online = true
        phone.td.setOnline(true)
        assertArrayEquals(content("Видео.mp4", 5_000_000), phone.read(chat, item))
        assertEquals(messages, chat.messages.size)
    }

    @Test
    fun `испорченная копия скачивается заново, а испорченный оригинал не показывается`() = runBlocking {
        val (phone, chat, item) = viewer("Снимок.jpg", 2_500_000)
        phone.read(chat, item)
        fun spoil(file: File, at: (Int) -> Int = { it / 2 }) = file.writeBytes(file.readBytes().also { it[at(it.size)] = (it[at(it.size)].toInt() xor 1).toByte() })
        val cached = File(phone.folder, "cache").walk().filter { it.isFile }.toList()
        cached.forEach { spoil(it) }
        assertArrayEquals(content("Снимок.jpg", 2_500_000), phone.read(chat, item))
        // Испорчен один заголовок, а читать начинают с середины.
        spoil(cached.single { it.name.endsWith("-0.0") }) { 20 }
        phone.engine.originals.open(chat.chatId, item).use { reader ->
            val one = ByteArray(1)
            assertEquals(1, reader.read(2_000_000, one, 0, 1))
            assertEquals(content("Снимок.jpg", 2_500_000)[2_000_000], one[0])
        }
        phone.engine.cache.clear()
        spoil(cloud.fileOf(chat, chat.messages.first { it.name.endsWith(".msd") }.id))
        assertThrows(SealBrokenException::class.java) { phone.read(chat, item) }
        Unit
    }

    @Test
    fun `закрытый просмотр не ждёт сеть`() = runBlocking {
        val (phone, chat, item) = viewer("Видео.mp4", 5_000_000)
        phone.td.override = { if (it.type == "downloadFile") "" else null }
        val reader = phone.engine.originals.open(chat.chatId, item)
        var ended = false
        val reading = Thread {
            try {
                reader.read(0, ByteArray(10), 0, 10)
            } catch (_: IOException) {
                ended = true
            }
        }.apply { start() }
        Thread.sleep(200)
        assertTrue(reading.isAlive)
        reader.close()
        reading.join(3000)
        assertTrue(ended)
    }
}

/** Замок, неотправленные снимки и выбор групп. */
class PhoneTest : Lab() {
    @Test
    fun `читаются только выбранные группы, чужие файлы не трогаются`() = runBlocking {
        val other = cloud.addChat("Личная переписка")
        cloud.addChat("Открытая").address = "otkrytaya"
        cloud.addChat("Чужой канал", channel = true).status = "chatMemberStatusMember"
        val (device, chat) = newArchive()
        assertEquals(listOf("Личная переписка", "Мой архив"), device.engine.chats.list().map { it.title })
        cloud.accept(chat, File(home, "отпуск.jpg").apply { writeText("чужое") })
        packed(device, chat, "Лиса.jpg")
        sent(device)
        until("свои файлы учтены") { device.archive(chat).files.size == 2 }
        device.engine.erase(chat.chatId, device.item(chat, "Лиса.jpg")!!)
        assertEquals("отпуск.jpg", chat.messages.single().name)
        assertTrue(device.td.requestsOf("searchChatMessages").all { it.long("chat_id") == chat.chatId })
        assertTrue(device.td.requestsOf("getChat").none { it.long("chat_id") == other.chatId })
    }

    @Test
    fun `неотправленные снимки дожидаются и после перезапуска`() = runBlocking {
        val (device, chat) = newArchive()
        val key = device.engine.lock.lease()!!
        repeat(3) { device.engine.drafts.add(key, BytesSource("Снимок $it.jpg", content("Снимок $it.jpg", 90_000)), Device.facts("a.jpg")) }
        device.crash()
        // Обрывок шифрования, на котором приложение остановилось.
        File(device.folder, "drafts/обрывок").mkdirs()
        device.start()
        assertTrue(device.engine.drafts.state.value.isEmpty())
        device.engine.lock.unlock(Device.PASSWORD)
        until("снимки видны") { device.engine.drafts.state.value.size == 3 }
        assertFalse(File(device.folder, "drafts/обрывок").exists())
        val category = device.engine.addCategory(chat.chatId, "Лисы")
        val drafts = device.engine.drafts.state.value
        device.engine.drafts.remove(drafts[1])
        device.engine.drafts.send(listOf(drafts[0], drafts[2]), chat.chatId, category, "у реки")
        sent(device)
        val item = device.item(chat, "Снимок 2.jpg")!!
        assertEquals("у реки" to category, item.comment to item.category)
        assertArrayEquals(content("Снимок 2.jpg", 90_000), device.read(chat, item))
        assertTrue(File(device.folder, "drafts").list().orEmpty().isEmpty())
    }

    @Test
    fun `ключ меняет пароль, откладывается и переносится`() = runBlocking {
        val (device, _) = newArchive()
        val lock = device.engine.lock
        val recovery = lock.export("п")
        assertTrue(lock.isRight(Device.PASSWORD) && !lock.isRight("другой"))
        assertTrue(lock.changePassword(Device.PASSWORD, "новый пароль") && !lock.changePassword(Device.PASSWORD, "ещё"))
        lock.lock()
        assertTrue(!lock.unlock(Device.PASSWORD) && lock.unlock("новый пароль"))
        assertThrows(IllegalStateException::class.java) { lock.create("второй архив поверх первого") }
        lock.setAside()
        assertEquals(LockState.EMPTY, lock.state.value)
        assertEquals(1, device.folder.list { _, name -> name.startsWith("key.bin.") && name.endsWith(".old") }!!.size)
        assertTrue(lock.import(recovery, "п", "третий пароль"))
        assertEquals(LockState.LOCKED, ArchiveLock(File(device.folder, "key.bin"), File(device.folder, "finger.bin"), ReversingCipher).state.value)
    }

    @Test
    fun `незнакомые поля и записи переживают правку`() = runBlocking {
        val (device, chat) = newArchive()
        val item = packed(device, chat, "Лиса.jpg")
        val extra = kotlinx.serialization.json.JsonPrimitive("из будущего")
        device.engine.edit(chat.chatId, item.id) { it.copy(other = mapOf("место" to extra), created = OffsetDateTime.parse("2024-05-06T07:08:09.1234567+05:00")) }
        sent(device)
        val phone = second(device.engine.lock.export("п"), "п")
        phone.connect(chat)
        until("материал виден") { phone.item(chat, "Лиса.jpg") != null }
        phone.engine.edit(chat.chatId, item.id) { it.copy(comment = "ещё правка") }
        until("правка дошла") { device.item(chat, "Лиса.jpg")?.comment == "ещё правка" }
        val back = device.item(chat, "Лиса.jpg")!!
        assertEquals(extra, back.other["место"])
        assertEquals("2024-05-06T07:08:09.123+05:00", back.created.toString())
    }
}

/** Телефон и компьютер понимают друг друга. Образцы лежат в папке vectors, их пишут обе программы. */
class ComputerTest : Lab() {
    @Test
    fun `архив с компьютера открывается и правится на телефоне`() = runBlocking {
        val sample = File(System.getProperty("vectors")!!, "cloud-windows")
        val folder = File(home, "server-windows").also { sample.copyRecursively(it) }
        val server = FakeCloud(folder)
        val chat = server.chats.single { it.title == "Мой архив" }
        val phone = newDevice(server = server)
        assertTrue(phone.engine.lock.import(File(sample, "key.mskey").readText(), "лиса и ёжик", Device.PASSWORD))
        until("каталог открыт") { phone.engine.catalog.state.value != null }
        phone.connect(chat)
        until("каталог с компьютера") { phone.archive(chat).run { items.size == 2 && categories.size == 1 } }
        val fox = phone.item(chat, "Лиса у реки.jpg")!!
        assertEquals("у моста, «в снегу»" to "Лисы", fox.comment to phone.archive(chat).categories.getValue(fox.category).card.name)
        assertArrayEquals(Device.THUMB, phone.engine.synchronizer.thumbOf(chat.chatId, phone.archive(chat).items.getValue(fox.id).file))
        assertArrayEquals(content("Лиса у реки.jpg", 60_000), phone.read(chat, fox))
        val video = phone.item(chat, "Длинное видео.mp4")!!
        assertEquals(3 to ItemType.VIDEO, video.parts to video.type)
        assertArrayEquals(content("Длинное видео.mp4", 2_400_000), phone.read(chat, video))
        // Повтор узнаётся, хотя первый файл добавил компьютер.
        assertTrue(phone.pack(chat, "повтор.mp4", content("Длинное видео.mp4", 2_400_000)) is PackResult.Duplicate)

        val dogs = phone.engine.addCategory(chat.chatId, "Собаки")
        phone.engine.edit(chat.chatId, fox.id) { it.copy(comment = "исправлено на телефоне", category = dogs) }
        val photo = packed(phone, chat, "Снимок с телефона.jpg", 1_300_000)
        phone.engine.edit(chat.chatId, photo.id) { it.copy(created = OffsetDateTime.parse("2024-05-06T07:08:09.123+05:00")) }
        sent(phone)
        System.getProperty("writeVectors")?.let { target ->
            val place = File(target, "cloud-android").apply { deleteRecursively() }
            folder.copyRecursively(place)
            File(place, "key.mskey").writeText(phone.engine.lock.export("лиса и ёжик"))
        }
        Unit
    }
}
