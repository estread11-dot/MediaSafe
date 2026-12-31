package com.mediasafe.app

import com.mediasafe.app.crypto.KeyPurpose
import com.mediasafe.app.crypto.Sealed
import com.mediasafe.app.storage.OptionsStore
import com.mediasafe.app.storage.SortBy
import com.mediasafe.app.vault.Catalog
import com.mediasafe.app.vault.ItemType
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.time.OffsetDateTime
import java.util.zip.GZIPOutputStream

/** Приложение обновили: записи первой версии читаются, и ничего не теряется. */
class UpdateTest : Lab() {
    @Test
    fun `каталог первой версии открывается`() = runBlocking {
        val device = newDevice()
        device.engine.lock.create(Device.PASSWORD)
        val key = device.engine.lock.lease()!!
        val (fox, foxes, card) = listOf("a", "b", "c").map { it.repeat(32) }
        val text = """[{"chat":-1000001000001,"title":"Мой архив","channel":false,"newest":5242880,"complete":true,"cards":{
            "$card.msc":{"kind":"item","id":"$fox","rev":1,"at":"2026-12-26T18:00:00.123+03:00","name":"Лиса.jpg","type":"photo","mime":"image/jpeg","size":200000,"parts":1,"part":1992294400,
            "created":"2026-05-06T10:00:00.000+03:00","category":"$foxes","comment":"у реки","width":4000,"height":3000,"seconds":0.0,"print":"00","thumb":35},
            "${"d".repeat(32)}.msc":{"kind":"category","id":"$foxes","rev":2,"at":"2026-12-26T17:00:00.000+03:00","name":"Лисы","order":0,"gone":false,"icon":"🦊","thumb":0}},
            "files":{"$fox-0.msd":3145728,"$card.msc":4194304},"old":{"${"e".repeat(32)}.msc":""}}]"""
        val packed = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray()) } }.toByteArray()
        val file = File(home, "catalog-1.0.bin").apply { writeBytes(Sealed.seal(packed, key.of(KeyPurpose.CATALOG), "mediasafe/v1/catalog".toByteArray())) }
        val catalog = Catalog(file).apply { open(key) }
        val archive = catalog.all.single()
        val item = archive.items.values.single().card
        assertEquals(Triple("Лиса.jpg", ItemType.PHOTO, "у реки"), Triple(item.name, item.type, item.comment))
        // Дня добавления тогда ещё не записывали, но карточку не правили, и он известен.
        assertEquals(OffsetDateTime.parse("2026-12-26T18:00:00.123+03:00").toInstant(), item.addedAt.toInstant())
        // Программа для Windows уже успела поставить категории значок.
        assertEquals("🦊", archive.liveCategories.single().icon)
        assertEquals(0L to 2, archive.reserveId to archive.files.size)
        // Дальше каталог живёт уже в новом виде.
        catalog.change(archive.chatId) { it.copy(face = "abc", faceKey = "метка", copies = mapOf("$card.msc" to 7L)) }
        catalog.save()
        assertEquals(catalog.all, Catalog(file).apply { open(key) }.all)
    }

    @Test
    fun `настройки первой версии остаются`() {
        val file = File(home, "settings.json").apply { writeText("""{"theme":"DARK","cacheLimit":2147483648,"lockAfterMinutes":5,"showAsList":true,"sort":"SIZE","sortBackwards":true,"hideOnShots":false,"keySaved":true,"lastCategory":"x","checkedAt":77}""") }
        val options = OptionsStore(file).state.value
        assertEquals(listOf(2L shl 30, 5, SortBy.SIZE, false, true, 77L), options.run { listOf(cacheLimit, lockAfterMinutes, sort, hideOnShots, keySaved, checkedAt) })
        // В версии 1.5 чат можно было показать плитками и по типу. Таких слов больше нет, но остальное должно уцелеть.
        file.writeText("""{"theme":"DARK","view":"TILES","sort":"TYPE","keySaved":true,"textSize":20}""")
        assertEquals(listOf(SortBy.DATE, true, 20), OptionsStore(file).state.value.run { listOf(sort, keySaved, textSize) })
    }

    @Test
    fun `песни по пропуску открываются и при запертом архиве`() = runBlocking {
        val (first, chat) = newArchive()
        val songs = listOf("Утро.mp3", "Вечер.mp3").map { packed(first, chat, it, 2_500_000) }
        sent(first)
        val phone = second(first.engine.lock.export("п"), "п")
        phone.connect(chat)
        until("песни видны") { phone.archive(chat).items.size == 2 }
        val pass = phone.engine.originals.pass(songs.map { chat.chatId to it })
        phone.engine.lock.lock()
        until("каталог забыт") { phone.engine.catalog.state.value == null }
        delay(100)
        assertThrows(IOException::class.java) { phone.engine.originals.open(chat.chatId, songs[0]) }
        for (song in songs) assertArrayEquals(content(song.name, 2_500_000), pass.open(chat.chatId, song).use { it.readAll() })
        // Музыку выключили: вместе с пропуском забыт и ключ.
        pass.close()
        assertThrows(IOException::class.java) { pass.open(chat.chatId, songs[0]).use { it.readAll() } }
        Unit
    }
}
