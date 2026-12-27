package com.mediasafe.app

import com.mediasafe.app.fake.FakeChat
import com.mediasafe.app.storage.LockState
import com.mediasafe.app.telegram.Refusal
import com.mediasafe.app.telegram.TdError
import com.mediasafe.app.telegram.bool
import com.mediasafe.app.telegram.long
import com.mediasafe.app.telegram.type
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.DocName
import com.mediasafe.app.vault.ItemCard
import com.mediasafe.app.work.Draft
import com.mediasafe.app.work.ImportJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Страховка: запасная группа возвращает то, что удалили мимо приложения, и не возвращает удалённое нарочно. */
class ReserveTest : Lab() {
    private fun reserveOf(device: Device, chat: FakeChat) = cloud.chats.single { it.chatId == device.archive(chat).reserveId }
    private fun names(chat: FakeChat) = chat.messages.map { it.name }.sorted()

    /** В обеих группах лежит одно и то же, и ни одного файла дважды. */
    private suspend fun same(device: Device, chat: FakeChat) {
        sent(device)
        until("группы совпали") { names(chat) == names(reserveOf(device, chat)) }
        assertEquals(chat.messages.size, chat.messages.map { it.name }.distinct().size)
        until("страховка довольна") { device.engine.reserve.views.value[chat.chatId]?.let { it.left == 0 && !it.isLost && it.trouble == null } == true }
    }

    private suspend fun insured(vararg files: String): Pair<Device, FakeChat> {
        val (device, chat) = newArchive()
        for (name in files) packed(device, chat, name)
        sent(device)
        until("группа просмотрена") { device.archive(chat).isComplete }
        device.engine.insure(chat.chatId)
        same(device, chat)
        return device to chat
    }

    private suspend fun insuredSecond(first: Device, chat: FakeChat, items: Int): Device {
        val device = second(first.engine.lock.export("п"), "п")
        device.connect(chat)
        until("архив на втором устройстве") { device.archive(chat).let { it.reserveId != 0L && it.items.size == items } }
        return device
    }

    private fun messagesOf(chat: FakeChat, archive: Archive, item: ItemCard) = chat.messages.filter { it.name.startsWith(item.id) || it.name == archive.items.getValue(item.id).file }.map { it.id }

    @Test
    fun `копии делает сам Telegram, заново ничего не загружается`() = runBlocking {
        val (device, chat) = insured("Лиса.jpg", "Прыжок.mp4")
        val reserve = reserveOf(device, chat)
        assertEquals("Мой архив, запасная" to true, reserve.title to reserve.archived)
        // В списке групп для выбора её нет, а чужая группа с похожим названием есть.
        cloud.addChat("Канистра, запасная")
        assertEquals(listOf("Канистра, запасная", "Мой архив"), device.engine.chats.list().map { it.title })
        // Три отправки: два материала по два файла и карточка о запасной группе.
        assertEquals(5, device.td.requestsOf("sendMessage").size)
        packed(device, chat, "Ещё одна.jpg")
        same(device, chat)
        assertEquals(7, device.td.requestsOf("sendMessage").size)
        assertTrue(device.td.requestsOf("forwardMessages").all { it.bool("send_copy") })
    }

    @Test
    fun `удалённое в Telegram по ошибке возвращается`() = runBlocking {
        val (device, chat) = insured("Лиса.jpg", "Прыжок.mp4", "Пёс.jpg")
        val returned = mutableListOf<Int>()
        device.engine.reserve.restored = { _, count -> returned += count }
        val archive = device.archive(chat)
        val fox = device.item(chat, "Лиса.jpg")!!
        device.td.deleteByHand(chat, messagesOf(chat, archive, fox) + messagesOf(chat, archive, device.item(chat, "Пёс.jpg")!!))
        until("приложение заметило удаление") { device.archive(chat).items.size == 1 }
        until("материалы вернулись") { device.archive(chat).items.size == 3 && returned.size == 1 }
        assertEquals(listOf(2), returned)
        same(device, chat)
        device.engine.cache.clear()
        assertArrayEquals(content("Лиса.jpg", 200_000), device.read(chat, device.item(chat, "Лиса.jpg")!!))
        assertTrue(fox.addedAt.isEqual(device.item(chat, "Лиса.jpg")!!.addedAt))
        assertEquals(7, device.td.requestsOf("sendMessage").size)
    }

    @Test
    fun `возвращается даже очищенная переписка`() = runBlocking {
        val (device, chat) = insured("Лиса.jpg", "Прыжок.mp4")
        device.engine.addCategory(chat.chatId, "Лисы", "🦊")
        same(device, chat)
        val before = names(chat)
        device.td.deleteByHand(chat, chat.messages.map { it.id })
        until("всё вернулось") { chat.messages.size == before.size }
        assertEquals(before, names(chat))
        until("и материалы, и категория") { device.archive(chat).let { it.items.size == 2 && it.liveCategories.singleOrNull()?.icon == "🦊" } }
        same(device, chat)
    }

    @Test
    fun `удалённое нарочно остаётся удалённым везде`() = runBlocking {
        val (device, chat) = insured("Лиса.jpg", "Прыжок.mp4", "Пёс.jpg")
        val second = insuredSecond(device, chat, 3)
        val count = chat.messages.size
        device.engine.erase(chat.chatId, device.item(chat, "Лиса.jpg")!!)
        second.engine.erase(chat.chatId, second.item(chat, "Пёс.jpg")!!)
        for (known in listOf(device, second)) until("удалено на обоих устройствах") { known.archive(chat).items.size == 1 }
        // Этого времени страховке хватило бы, чтобы вернуть удалённое несколько раз.
        delay(2500)
        assertEquals(count - 4, chat.messages.size)
        assertEquals(count - 4, reserveOf(device, chat).messages.size)
        assertEquals(listOf("Прыжок.mp4"), second.archive(chat).items.values.map { it.card.name })
    }

    @Test
    fun `два устройства не возвращают одно и то же дважды`() = runBlocking {
        val (device, chat) = insured("Лиса.jpg", "Прыжок.mp4")
        val both = listOf(device, insuredSecond(device, chat, 2))
        val before = names(chat)
        device.td.deleteByHand(chat, chat.messages.map { it.id })
        for (known in both) until("вернулось") { known.archive(chat).items.size == 2 }
        until("лишних копий нет") { names(chat) == before }
        for (known in both) until("после уборки всё на месте") { known.archive(chat).items.size == 2 }
        // Удаление после этого не оставляет в группе ничего.
        device.engine.erase(chat.chatId, device.item(chat, "Лиса.jpg")!!)
        until("удалено без остатка") { chat.messages.size == before.size - 2 }
    }

    @Test
    fun `удаление, замеченное после открытия архива, тоже отменяется`() = runBlocking {
        val (device, chat) = insured("Лиса.jpg")
        val ids = chat.messages.map { it.id }
        device.engine.lock.lock()
        until("каталог забыт") { device.engine.catalog.state.value == null }
        device.td.deleteByHand(chat, ids)
        delay(300)
        assertEquals(LockState.LOCKED to 0, device.engine.lock.state.value to chat.messages.size)
        assertTrue(device.engine.lock.unlock(Device.PASSWORD))
        until("вернулось после открытия") { device.engine.catalog.find(chat.chatId)?.items?.size == 1 && chat.messages.size == ids.size }
    }

    @Test
    fun `удалённую целиком группу заменяет запасная`() = runBlocking {
        val (device, chat) = insured("Лиса.jpg", "Прыжок.mp4")
        val foxes = device.engine.addCategory(chat.chatId, "Лисы")
        same(device, chat)
        val reserve = reserveOf(device, chat)
        device.td.setPhoto(chat, ByteArray(2000) { 7 })
        until("логотип узнан") { device.archive(chat).face.isNotEmpty() }
        // Пока связи нет, в очередь встаёт ещё один снимок, и тут группу удаляют.
        cloud.online = false
        device.td.setOnline(false)
        until("связи нет") { !device.engine.account.online.value }
        packed(device, chat, "Опоздавший.jpg", category = foxes)
        device.td.deleteByHand(chat)
        cloud.online = true
        device.td.setOnline(true)
        until("приложение заметило, что группы нет") { device.engine.places.value.let { chat.chatId in it && it[chat.chatId] == null } }

        device.engine.rescue(chat.chatId)
        assertNull(device.engine.catalog.find(chat.chatId))
        assertEquals(listOf("Лиса.jpg", "Опоздавший.jpg", "Прыжок.mp4"), device.archive(reserve).items.values.map { it.card.name }.sorted())
        assertEquals("Мой архив" to false, reserve.title to reserve.archived)
        same(device, reserve)
        assertTrue(device.archive(reserve).face.isNotEmpty())
        // У новой основной группы своя новая запасная.
        assertNotEquals(reserve.chatId, device.archive(reserve).reserveId)
        assertArrayEquals(content("Опоздавший.jpg", 200_000), device.read(reserve, device.item(reserve, "Опоздавший.jpg")!!))
        assertEquals("Лисы", device.archive(reserve).liveCategories.single().name)
    }

    @Test
    fun `пропажа запасной группы заметна, и её можно завести снова`() = runBlocking {
        val (device, chat) = insured("Лиса.jpg")
        val old = reserveOf(device, chat)
        device.td.deleteByHand(old)
        packed(device, chat, "Пёс.jpg")
        sent(device)
        until("копировать некуда") { device.engine.reserve.viewOf(chat.chatId).let { it.trouble != null || it.isLost } }
        device.engine.reserve.look(chat.chatId)
        assertTrue(device.engine.reserve.viewOf(chat.chatId).isLost)
        device.engine.insure(chat.chatId)
        assertNotEquals(old.chatId, device.archive(chat).reserveId)
        same(device, chat)
    }

    @Test
    fun `о новой запасной группе узнаёт и второе устройство`() = runBlocking {
        val (device, chat) = insured("Лиса.jpg", "Прыжок.mp4", "Пёс.jpg")
        val second = insuredSecond(device, chat, 3)
        until("второе устройство знает запасную группу") { second.archive(chat).copies.size == chat.messages.size }
        device.td.deleteByHand(reserveOf(device, chat))
        device.engine.reserve.look(chat.chatId)
        device.engine.insure(chat.chatId)
        same(device, chat)
        val reserve = reserveOf(device, chat)
        until("второе устройство узнало о новой") { second.archive(chat).reserveId == reserve.chatId }
        // Номера сообщений в новой группе другие. Удаление по прежним номерам стёрло бы чужое, а удалённое вернулось бы.
        second.engine.erase(chat.chatId, second.item(chat, "Лиса.jpg")!!)
        until("удалено в обеих группах") { names(chat) == names(reserve) && device.archive(chat).items.size == 2 }
        delay(1500)
        assertEquals(setOf("Прыжок.mp4", "Пёс.jpg"), device.archive(chat).items.values.map { it.card.name }.toSet())
        same(device, chat)
    }

    @Test
    fun `два устройства восстанавливают одну группу, а не заводят третью`() = runBlocking {
        val (device, chat) = insured("Лиса.jpg", "Прыжок.mp4")
        val second = insuredSecond(device, chat, 2)
        val reserve = reserveOf(device, chat)
        device.td.deleteByHand(chat)
        for (known in listOf(device, second)) until("обе программы заметили, что группы нет") { known.engine.places.value.let { chat.chatId in it && it[chat.chatId] == null } }
        device.engine.rescue(chat.chatId)
        same(device, reserve)
        val groups = cloud.chats.size
        second.engine.rescue(chat.chatId)
        assertEquals(groups, cloud.chats.size)
        assertEquals(device.archive(reserve).reserveId, second.archive(reserve).reserveId)
        assertEquals(2, second.archive(reserve).items.size)
        same(second, reserve)
    }

    @Test
    fun `карточка, которая не успела скопироваться, отправляется заново`() = runBlocking {
        val (device, chat) = insured("Лиса.jpg", "Прыжок.mp4")
        val foxes = device.engine.addCategory(chat.chatId, "Лисы")
        device.engine.edit(chat.chatId, device.item(chat, "Лиса.jpg")!!.id) { it.copy(comment = "у реки", category = foxes) }
        same(device, chat)
        val reserve = reserveOf(device, chat)
        // Группу удалили в тот миг, когда сами файлы уже скопировались, а последние карточки ещё нет.
        val archive = device.archive(chat)
        val cards = archive.items.values.map { it.file } + archive.categories.getValue(foxes).file
        device.td.deleteByHand(chat)
        until("группы нет") { device.engine.places.value.let { chat.chatId in it && it[chat.chatId] == null } }
        device.td.deleteByHand(reserve, reserve.messages.filter { it.name in cards }.map { it.id })
        device.engine.rescue(chat.chatId)
        same(device, reserve)
        assertEquals("у реки" to foxes, device.item(reserve, "Лиса.jpg")!!.let { it.comment to it.category })
        // Прежняя правка этой карточки в запасной группе осталась, и новая должна её перевесить на любом устройстве.
        val second = insuredSecond(device, reserve, 2)
        assertEquals("у реки", second.item(reserve, "Лиса.jpg")!!.comment)
        assertEquals("Лисы", second.archive(reserve).liveCategories.single().name)
    }

    @Test
    fun `несколько застрахованных групп не мешают друг другу`() = runBlocking {
        val (device, chat) = insured("Лиса.jpg")
        val other = cloud.addChat("Второй архив")
        device.connect(other)
        packed(device, other, "Кот.jpg")
        sent(device)
        until("вторая группа просмотрена") { device.archive(other).isComplete }
        device.engine.insure(other.chatId)
        for ((group, name) in listOf(chat to "Пёс.jpg", other to "Котёнок.jpg", chat to "Волк.jpg", other to "Рысь.jpg")) packed(device, group, name)
        same(device, chat)
        same(device, other)
        // И удалённое возвращается в обе.
        val before = names(chat) to names(other)
        for (group in listOf(chat, other)) device.td.deleteByHand(group, group.messages.map { it.id })
        until("вернулось в обе группы") { names(chat) == before.first && names(other) == before.second }
        same(device, chat)
        same(device, other)
    }

    @Test
    fun `правка с другого устройства не спорит с удалением`() = runBlocking {
        val (device, chat) = insured("Лиса.jpg", "Прыжок.mp4")
        val second = insuredSecond(device, chat, 2)
        val reserve = reserveOf(device, chat)
        val fox = device.item(chat, "Лиса.jpg")!!
        var edited = false
        device.td.override = { request ->
            if (request.type == "deleteMessages" && request.long("chat_id") == chat.chatId && !edited) {
                // Удаление уже началось, а второе устройство успело исправить тот же материал и скопировать карточку в запасную группу.
                edited = true
                val count = reserve.messages.size
                runBlocking {
                    second.engine.edit(chat.chatId, fox.id) { it.copy(comment = "у реки") }
                    until("правка скопирована", 10) { reserve.messages.size > count }
                }
            }
            null
        }
        device.engine.erase(chat.chatId, fox)
        for (known in listOf(device, second)) until("удалено на обоих устройствах") { known.archive(chat).items.size == 1 }
        until("и в обеих группах") { names(chat) == names(reserve) }
        // Раньше карточка возвращалась и снова стиралась без конца.
        fun copied() = listOf(device, second).sumOf { it.td.requestsOf("forwardMessages").size }
        val count = copied()
        delay(2500)
        assertEquals(count, copied())
        assertEquals(3, chat.messages.size)
        same(device, chat)
    }

    @Test
    fun `вторые копии в запасной группе не остаются`() = runBlocking {
        val (device, chat) = insured("Лиса.jpg", "Прыжок.mp4")
        val second = insuredSecond(device, chat, 2)
        val reserve = reserveOf(device, chat)
        // Второе устройство скопировало то же самое ещё раз, и в ту же минуту материал удаляют.
        assertEquals(chat.messages.size, second.engine.depot.copy(chat.chatId, chat.messages.map { it.id }, reserve.chatId).files.size)
        device.engine.erase(chat.chatId, device.item(chat, "Лиса.jpg")!!)
        until("вторых копий нет") { names(chat) == names(reserve) }
        delay(1500)
        assertEquals(listOf("Прыжок.mp4"), device.archive(chat).items.values.map { it.card.name })
        same(device, chat)
    }

    @Test
    fun `удаление не ждёт, пока скопируется весь архив`() = runBlocking {
        val (device, chat) = newArchive()
        for (i in 0 until 110) packed(device, chat, "Снимок $i.jpg", 1000)
        sent(device)
        until("группа просмотрена") { device.archive(chat).let { it.isComplete && it.files.size == 220 } }
        val portions = AtomicInteger()
        val erased = CountDownLatch(1)
        device.td.override = { request ->
            // Вторая порция уходит, только когда удаление закончилось. Если оно ждёт конца копирования, этого не случится.
            if (request.type == "forwardMessages" && portions.incrementAndGet() == 2) erased.await(10, TimeUnit.SECONDS)
            null
        }
        device.engine.insure(chat.chatId)
        until("копирование началось") { portions.get() > 0 }
        withTimeout(8000) { device.engine.erase(chat.chatId, device.item(chat, "Снимок 7.jpg")!!) }
        erased.countDown()
        same(device, chat)
        assertEquals(109, device.archive(chat).items.size)
    }

    @Test
    fun `если архив тем временем заперли, не удаляется ничего`() = runBlocking {
        val (device, chat) = insured("Лиса.jpg")
        val count = chat.messages.size
        device.engine.lock.lock()
        until("каталог забыт") { device.engine.catalog.state.value == null }
        var isErased = false
        try {
            device.engine.reserve.forget(chat.chatId, chat.messages.map { it.name }.toSet()) { isErased = true }
            fail("Удалять при запертом архиве нельзя")
        } catch (_: TdError) {
        }
        assertEquals(false to count, isErased to chat.messages.size)
        assertTrue(device.engine.lock.unlock(Device.PASSWORD))
        until("материал на месте") { device.engine.catalog.find(chat.chatId)?.items?.size == 1 }
        same(device, chat)
    }

    @Test
    fun `то, что ещё шифруется, уходит в восстановленную группу`() = runBlocking {
        val (device, chat) = insured("Первая.jpg")
        device.td.deleteByHand(chat)
        until("группы нет") { device.engine.places.value.let { chat.chatId in it && it[chat.chatId] == null } }
        // Один файл шифруется прямо сейчас, остальные ждут очереди, и тут архив восстанавливают.
        device.engine.importer.add((0 until 5).map { ImportJob(chat.chatId, BytesSource("Снимок $it.jpg", content("Снимок $it.jpg", 3_000_000)), Draft("Снимок $it.jpg")) })
        val number = device.engine.rescue(chat.chatId)
        val home = cloud.chats.single { it.chatId == number }
        until("зашифровано") { device.engine.importer.view.value == null }
        sent(device)
        until("все материалы в новой группе") { device.archive(home).items.size == 6 }
        same(device, home)
    }

    @Test
    fun `когда Telegram просит подождать, копирование ждёт`() = runBlocking {
        val (device, chat) = insured("Лиса.jpg")
        cloud.copyRefusal = 429 to "Too Many Requests: retry after 20"
        packed(device, chat, "Пёс.jpg")
        sent(device)
        until("просят подождать") { device.engine.reserve.viewOf(chat.chatId).trouble?.reason == Refusal.Reason.BUSY }
        val asked = device.td.requestsOf("forwardMessages").size
        device.engine.reserve.wake()
        delay(200)
        assertEquals(asked, device.td.requestsOf("forwardMessages").size)
        cloud.copyRefusal = null
        same(device, chat)
    }

    @Test
    fun `страховку можно отключить`() = runBlocking {
        val (device, chat) = insured("Лиса.jpg")
        val reserve = reserveOf(device, chat)
        device.engine.uninsure(chat.chatId)
        assertEquals(0L, device.archive(chat).reserveId)
        sent(device)
        val count = reserve.messages.size
        device.td.deleteByHand(chat, messagesOf(chat, device.archive(chat), device.item(chat, "Лиса.jpg")!!))
        until("удалено") { device.archive(chat).items.isEmpty() }
        delay(1500)
        assertTrue(device.archive(chat).items.isEmpty())
        assertEquals(count, reserve.messages.size)
    }

    @Test
    fun `логотип группы и картинка категории видны на втором устройстве`() = runBlocking {
        val (device, chat) = newArchive()
        val picture = ByteArray(3000) { (it * 7).toByte() }
        device.td.setPhoto(chat, picture)
        until("логотип узнан") { device.archive(chat).face.isNotEmpty() }
        assertArrayEquals(picture, java.util.Base64.getDecoder().decode(device.archive(chat).face))
        val foxes = device.engine.addCategory(chat.chatId, "Лисы", picture = picture)
        device.engine.changeCategory(chat.chatId, foxes) { it.copy(name = "Лисы и лисята") }
        val item = packed(device, chat, "Лиса.jpg", category = foxes)
        sent(device)
        // День добавления остаётся прежним и после правки, и на другом устройстве.
        device.engine.edit(chat.chatId, item.id) { it.copy(comment = "у реки") }
        sent(device)
        val second = second(device.engine.lock.export("п"), "п")
        second.connect(chat)
        until("всё видно") { second.archive(chat).let { it.face.isNotEmpty() && it.liveCategories.singleOrNull()?.name == "Лисы и лисята" && second.item(chat, "Лиса.jpg")?.rev == 2 } }
        val held = second.archive(chat).categories.getValue(foxes)
        assertArrayEquals(picture, second.engine.synchronizer.thumbOf(chat.chatId, held.file))
        assertTrue(second.item(chat, "Лиса.jpg")!!.addedAt.isEqual(item.addedAt))
        assertTrue(chat.messages.all { DocName.parse(it.name) != null })
        device.td.setPhoto(chat, null)
        until("логотип убрали") { second.archive(chat).face.isEmpty() }
    }
}
