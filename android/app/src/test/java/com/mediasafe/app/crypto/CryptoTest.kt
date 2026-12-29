package com.mediasafe.app.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.security.SecureRandom

class CryptoTest {
    private val bound = "mediasafe/v1/content/00112233445566778899aabbccddeeff/0/1".toByteArray()
    private val light = PasswordCost(8 * 1024, 1, 1)

    private fun known() = ArchiveKey(ByteArray(32) { it.toByte() })
    private fun pattern(size: Int) = ByteArray(size) { (it * 31 + (it shr 8)).toByte() }
    private fun sample(name: String): ByteArray = checkNotNull(javaClass.classLoader!!.getResourceAsStream(name)) { "Нет образца $name" }.use { it.readBytes() }
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    @Test
    fun `рабочие ключи те же, что и на компьютере`() {
        val text = String(sample("keys.json"))
        for (purpose in KeyPurpose.entries) assertTrue(purpose.name, "\"purpose\": \"${purpose.label}\", \"key\": \"${known().of(purpose).hex()}\"" in text)
    }

    @Test
    fun `файлы с компьютера открываются`() {
        // Эти образцы записала программа для Windows.
        for (size in listOf(0, 11, 1048520, 1048521)) {
            val data = sample("windows-$size.msd")
            assertEquals(data.size.toLong(), Sealed.sealedLength(size.toLong()))
            assertArrayEquals(pattern(size), Sealed.open(data, known().of(KeyPurpose.CONTENT), bound))
        }
    }

    @Test
    fun `ключ восстановления с компьютера открывается`() {
        val key = RecoveryKey.unwrap(String(sample("windows.mskey")), "лиса и ёжик")
        assertArrayEquals(known().of(KeyPurpose.CONTENT), key!!.of(KeyPurpose.CONTENT))
    }

    private val info = LinkInfo(12345678, "0123456789abcdef0123456789abcdef", "79990000001", listOf(LinkedGroup(-1001234567890, "Мой архив 🦊", false), LinkedGroup(-1009876543210, "Канал", true)))

    @Test
    fun `код подключения с компьютера открывается`() {
        val link = LinkCode.unwrap(String(sample("windows.mslink")), "лиса и ёжик")!!
        assertTrue(link.key sameAs known())
        assertEquals(info, link.info)
    }

    @Test
    fun `код подключения открывается только с паролем и ничего не выдаёт`() {
        val key = ArchiveKey.create()
        val text = LinkCode.wrap(key, info, "лиса и ёжик", light)
        val link = LinkCode.unwrap(" $text\n", "лиса и ёжик")!!
        assertTrue(link.key sameAs key)
        assertEquals(info, link.info)
        assertNull(LinkCode.unwrap(text, "лиса и ежик"))
        for (secret in listOf(info.apiHash, info.phone, "12345678", "Мой архив")) assertFalse(secret, secret in text || secret in link.info.toString())
        // Ключ восстановления и код подключения друг за друга не сойдут.
        val recovery = RecoveryKey.wrap(key, "лиса и ёжик", light)
        assertEquals(listOf(true, false, false, true), listOf(LinkCode.looks(text), RecoveryKey.looks(text), LinkCode.looks(recovery), RecoveryKey.looks(recovery)))
        assertNull(LinkCode.unwrap(text.dropLast(4) + "AAAA", "лиса и ёжик"))
        // Самые длинные названия и много групп камеру не затруднят.
        val many = info.copy(groups = List(40) { LinkedGroup(-1_000_000_000_000 - it, "🦊".repeat(64), false) })
        val long = LinkCode.wrap(key, many, "п", light)
        assertEquals(List(6) { LinkedGroup(-1_000_000_000_000 - it, "🦊".repeat(16), false) }, LinkCode.unwrap(long, "п")!!.info.groups)
        assertTrue("${long.length} знаков", long.length < 900)
    }

    @Test
    fun `всё зашифрованное открывается снова`() {
        val key = ByteArray(32).also(SecureRandom()::nextBytes)
        for (size in listOf(0, 1, 1048519, 1048520, 1048521, 1048520 + 1048560, 1048520 + 1048560 + 1)) {
            val data = Sealed.seal(pattern(size), key, bound)
            assertEquals(Sealed.sealedLength(size.toLong()), data.size.toLong())
            assertEquals(size.toLong(), Sealed.plainLength(data.size.toLong()))
            assertArrayEquals(pattern(size), Sealed.open(data, key, bound))
        }
    }

    @Test
    fun `если что-то не так, ничего не показывается`() {
        val key = ByteArray(32).also(SecureRandom()::nextBytes)
        val data = Sealed.seal(pattern(2_500_000), key, bound)
        fun refused(spoiled: ByteArray, other: ByteArray = key, place: ByteArray = bound) {
            assertThrows(SealBrokenException::class.java) { Sealed.open(spoiled, other, place) }
        }
        refused(data, other = ByteArray(32).also(SecureRandom()::nextBytes))
        refused(data, place = "другое место".toByteArray())
        for (at in listOf(0, 1, 20, 35, 40, 500_000, Sealed.SEGMENT, data.size - 1)) refused(data.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() })
        refused(data.copyOf(Sealed.SEGMENT))
        refused(data.copyOf(data.size - 1))
        refused(data + 0)
        refused(ByteArray(0))
        refused(ByteArray(30))
    }

    @Test
    fun `файл читается с любого места`() {
        val key = ByteArray(32).also(SecureRandom()::nextBytes)
        val plain = pattern(4_000_000)
        Sealed.reader(BytesChannel(Sealed.seal(plain, key, bound)), key, bound).use { reader ->
            assertEquals(plain.size.toLong(), reader.size())
            for (at in listOf(3_900_000, 10, 1_048_500, 2_000_000)) {
                val part = ByteBuffer.allocate(50_000)
                reader.position(at.toLong())
                while (part.hasRemaining()) check(reader.read(part) >= 0)
                assertArrayEquals(plain.copyOfRange(at, at + 50_000), part.array())
            }
        }
    }

    @Test
    fun `ключ восстановления открывает архив только с паролем`() {
        val key = ArchiveKey.create()
        val text = RecoveryKey.wrap(key, "лиса и ёжик", light)
        assertArrayEquals(key.of(KeyPurpose.CARD), RecoveryKey.unwrap("  $text\r\n", "лиса и ёжик")!!.of(KeyPurpose.CARD))
        assertNull(RecoveryKey.unwrap(text, "лиса и ежик"))
        // «й» одним знаком и «и» с отдельной чёрточкой — одна и та же буква.
        assertNotNull(RecoveryKey.unwrap(RecoveryKey.wrap(key, "\u0439", light), "\u0438\u0306"))
        val fields = text.split('.')
        fun with(at: Int, value: String) = fields.mapIndexed { i, field -> if (i == at) value else field }.joinToString(".")
        assertNull(RecoveryKey.unwrap(with(3, "2"), "лиса и ёжик"))
        for (bad in listOf(with(2, "8"), with(2, "99999999"), with(3, "0"), with(3, "-1"), with(0, "MSKEY2"), with(6, "короткий"), "просто текст", "")) assertFalse(bad, RecoveryKey.looks(bad))
    }

    @Test
    fun `стёртым ключом ничего не открыть`() {
        val key = ArchiveKey.create()
        key.erase()
        assertThrows(IllegalStateException::class.java) { key.of(KeyPurpose.CARD) }
        assertEquals("Ключ стёрт", key.toString())
    }

    /** Образцы для проверки на компьютере. Записываются, только если попросили: -DwriteVectors=папка. */
    @Test
    fun `образцы для компьютера`() {
        val folder = System.getProperty("writeVectors") ?: return
        val text = RecoveryKey.wrap(known(), "лиса и ёжик", PasswordCost(8 * 1024, 2, 2))
        File(folder, "android.mskey").writeText(text)
        File(folder, "android.mslink").writeText(LinkCode.wrap(known(), info, "лиса и ёжик", PasswordCost(8 * 1024, 2, 2)))
    }
}
