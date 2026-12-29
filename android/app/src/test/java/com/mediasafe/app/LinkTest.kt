package com.mediasafe.app

import com.mediasafe.app.crypto.LinkCode
import com.mediasafe.app.storage.LockState
import com.mediasafe.app.telegram.SignIn
import com.mediasafe.app.telegram.TdError
import com.mediasafe.app.telegram.string
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Телефон подключается по коду с экрана: набирать ключи, номер и искать группу не надо. */
class LinkTest : Lab() {
    private suspend fun fresh(name: String): Device {
        cloud.signedIn = false
        return newDevice(name, keys = false).also { until("ключей нет") { it.engine.account.state.value is SignIn.NeedKeys } }
    }

    @Test
    fun `по коду подставляется всё, остаётся только ответить Telegram`() = runBlocking {
        val (first, chat) = newArchive()
        val item = packed(first, chat, "Лиса.jpg")
        sent(first)
        assertNull(first.engine.link("не тот пароль"))
        val code = first.engine.link(Device.PASSWORD)!!

        val phone = fresh("новый телефон")
        val link = LinkCode.unwrap(code, Device.PASSWORD)!!
        assertTrue(phone.engine.join(link, Device.PASSWORD))
        assertEquals(LockState.OPEN, phone.engine.lock.state.value)
        until("Telegram ждёт код") { phone.engine.account.state.value is SignIn.NeedCode }
        assertEquals(listOf("+79990000001"), phone.td.requestsOf("setAuthenticationPhoneNumber").map { it.string("phone_number") })
        phone.engine.account.sendCode("12345")

        // Группу выбирать не пришлось, а материалы нашлись сами.
        until("каталог прочитан") { phone.item(chat, "Лиса.jpg") != null }
        assertArrayEquals(content("Лиса.jpg", 200_000), phone.read(chat, item))
        assertEquals("Мой архив", phone.archive(chat).title)
        assertTrue(phone.engine.options.state.value.keySaved)
        assertTrue(phone.td.requestsOf("createNewSupergroupChat").isEmpty())
        // Тот же пароль открывает архив и дальше.
        phone.engine.lock.lock()
        assertFalse(phone.engine.lock.unlock("не тот пароль"))
        assertTrue(phone.engine.lock.unlock(Device.PASSWORD))
    }

    @Test
    fun `если номер не подошёл, его спрашивают`() = runBlocking {
        val (first, _) = newArchive()
        val link = LinkCode.unwrap(first.engine.link(Device.PASSWORD)!!, Device.PASSWORD)!!
        val phone = fresh("новый телефон")
        phone.td.override = { request -> if (request.string("phone_number") == "+79990000001") """{"@type":"error","code":400,"message":"PHONE_NUMBER_INVALID"}""" else null }
        assertTrue(phone.engine.join(link, Device.PASSWORD))
        until("номер спрашивают") { phone.engine.account.state.value is SignIn.NeedPhone }
        assertEquals("PHONE_NUMBER_INVALID", ((phone.engine.account.state.value as SignIn.NeedPhone).refusal as TdError).message)
        phone.engine.account.sendPhone("+79990000002")
        until("Telegram ждёт код") { phone.engine.account.state.value is SignIn.NeedCode }
        // Другой номер: прежний сам больше не называется, иначе пришёл бы незваный код.
        phone.engine.account.signOut()
        until("номер спрашивают снова") { phone.engine.account.state.value == SignIn.NeedPhone() }
        assertEquals(2, phone.td.requestsOf("setAuthenticationPhoneNumber").size)
    }

    @Test
    fun `чужой архив свой не затирает, а свой просто подключает группы`() = runBlocking {
        val (first, chat) = newArchive()
        val link = LinkCode.unwrap(first.engine.link(Device.PASSWORD)!!, Device.PASSWORD)!!
        val other = newDevice("другой телефон")
        other.engine.lock.create("свой пароль")
        until("каталог открыт") { other.engine.catalog.state.value != null }
        assertFalse(other.engine.join(link, Device.PASSWORD))
        assertTrue(other.engine.catalog.all.isEmpty())
        // Запертый чужой архив тоже цел.
        other.engine.lock.lock()
        assertFalse(other.engine.join(link, Device.PASSWORD))
        assertTrue(other.engine.lock.unlock("свой пароль"))

        // Архив тот же, но группы на этом телефоне ещё нет.
        val same = second(first.engine.lock.export(Device.PASSWORD), Device.PASSWORD)
        assertTrue(same.engine.join(link, Device.PASSWORD))
        until("группа найдена") { same.engine.places.value[chat.chatId] != null }
        assertEquals(listOf(chat.chatId), same.engine.catalog.all.map { it.chatId })
        assertTrue(same.td.requestsOf("setAuthenticationPhoneNumber").isEmpty())
    }
}
