package com.mediasafe.app

import com.mediasafe.app.work.PageClosedException
import com.mediasafe.app.work.Release
import com.mediasafe.app.work.UpdateBrokenException
import com.mediasafe.app.work.Updates
import com.mediasafe.app.work.Web
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64

/** Обновление приложения: узнать, проверить подпись и скачать. В настоящую сеть не ходит. */
class UpdatesTest {
    private val home: File = Files.createTempDirectory("updates-").toFile()
    private val pages = HashMap<String, ByteArray>()
    private var online = true
    private val web = Web { address -> if (!online) throw IOException("Нет сети") else ByteArrayInputStream(pages[address] ?: throw PageClosedException()) }
    private val signer = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private val app = "новое приложение ".repeat(9000).toByteArray()

    @After
    fun clean() {
        home.deleteRecursively()
    }

    private fun updates(key: String = Base64.getEncoder().encodeToString(signer.public.encoded)) = Updates(File(home, "update"), 5, web, key)

    private fun post(release: ByteArray, signature: ByteArray) {
        val note = buildJsonObject {
            put("release", Base64.getEncoder().encodeToString(release))
            put("signature", Base64.getEncoder().encodeToString(signature))
        }
        pages["${Updates.PAGE}/latest/download/update.json"] = note.toString().toByteArray()
    }

    private fun publish(version: String, code: Int, data: ByteArray = app, file: String = "MediaSafe.apk") {
        val hash = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
        val release = """{"version":"$version","date":"2027-01-02","notes":["Быстрее"],"windows":{"file":"x"},"android":{"file":${Json.encodeToString(file)},"size":${data.size},"sha256":"$hash","code":$code}}""".toByteArray()
        post(release, Signature.getInstance("SHA256withECDSA").apply { initSign(signer.private); update(release) }.sign())
        pages["${Updates.PAGE}/download/v$version/$file"] = data
    }

    private inline fun <reified T : Throwable> fails(work: () -> Unit) {
        try {
            work()
        } catch (e: Throwable) {
            if (e is T) return
            throw e
        }
        fail("Отказа не было")
    }

    @Test
    fun `описание, которое подписал openssl, читается`() = runBlocking {
        val sample = Json.parseToJsonElement(File("../../vectors/update.json").readText()).jsonObject.mapValues { it.value.jsonPrimitive.content }
        val (release, signature) = listOf("release", "signature").map { Base64.getDecoder().decode(sample.getValue(it)) }
        post(release, signature)
        val updates = updates(sample.getValue("key"))
        val found = updates.check()!!
        assertEquals(Triple("9.8.7", 987, 11L), Triple(found.version, found.android!!.code, found.android.size))
        assertEquals(listOf("Первое: «кавычки» и 🦊", "Второе"), found.notes)
        assertEquals(found, updates.found.value)

        // Поменяли одну букву, подпись или ключ: такое описание не принимается.
        for (at in listOf(0, 15, release.size - 1)) {
            post(release.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }, signature)
            fails<UpdateBrokenException> { updates.check() }
        }
        post(release, signature.copyOf(signature.size - 1))
        fails<UpdateBrokenException> { updates.check() }
        post(release, signature)
        fails<UpdateBrokenException> { updates(Updates.OWN_KEY).check() }
    }

    @Test
    fun `предлагается только более новая сборка`() = runBlocking {
        val updates = updates()
        fails<PageClosedException> { updates.check() }
        for ((code, isNewer) in listOf(6 to true, 50 to true, 5 to false, 4 to false)) {
            publish("1.$code.0", code)
            assertEquals(isNewer, updates.check() != null)
        }
        online = false
        fails<IOException> { updates.check() }
        assertEquals(listOf("1.7", "1.7.2", "2.0", "1.10"), listOf("1.7.0", "1.7.2", "2.0.0", "1.10").map { Release(it).number })
    }

    @Test
    fun `скачивается только то, что обещано`() = runBlocking {
        val updates = updates()
        publish("1.7.0", 6)
        val release = updates.check()!!
        val shares = mutableListOf<Float>()
        val file = updates.download(release) { shares += it }
        assertArrayEquals(app, file.readBytes())
        assertEquals(1f, shares.last())

        // От установки отказались и передумали: второй раз то же самое не качается. А испорченное качается заново.
        val page = "${Updates.PAGE}/download/v1.7.0/MediaSafe.apk"
        pages.remove(page)
        assertArrayEquals(app, updates.download(release) { }.readBytes())
        pages[page] = app
        file.writeBytes(app.reversedArray())
        assertArrayEquals(app, updates.download(release) { }.readBytes())
        updates.sweep()
        assertFalse(file.exists())

        // На странице лежит не то: длиннее, короче или другое.
        for (other in listOf(app + 1, app.copyOf(app.size - 1), app.reversedArray())) {
            pages["${Updates.PAGE}/download/v1.7.0/MediaSafe.apk"] = other
            fails<UpdateBrokenException> { updates.download(release) { } }
            assertFalse(file.exists())
        }
        // Имя, которое увело бы файл в другую папку, не принимается, даже если оно подписано.
        for (name in listOf("../evil.apk", "a/b.apk", "a b.apk", "", "app.apk\n")) {
            publish("1.7.0", 6, file = name)
            fails<UpdateBrokenException> { updates.download(updates.check()!!) { } }
        }
        assertNull(updates().found.value)
    }
}
