package com.mediasafe.app

import com.mediasafe.app.crypto.PasswordCost
import com.mediasafe.app.fake.FakeChat
import com.mediasafe.app.fake.FakeCloud
import com.mediasafe.app.fake.FakeTdlib
import com.mediasafe.app.fake.SchemeCheck
import com.mediasafe.app.storage.DeviceCipher
import com.mediasafe.app.telegram.DeviceInfo
import com.mediasafe.app.telegram.SignIn
import com.mediasafe.app.vault.Archive
import com.mediasafe.app.vault.ItemCard
import com.mediasafe.app.vault.ItemType
import com.mediasafe.app.work.Draft
import com.mediasafe.app.work.Facts
import com.mediasafe.app.work.PackResult
import com.mediasafe.app.work.Source
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant

/** Вместо защищённого хранилища переворачивает запись: видно, что открытым текстом ничего не пишется. */
object ReversingCipher : DeviceCipher {
    override fun protect(data: ByteArray) = data.reversedArray()
    override fun unprotect(data: ByteArray): ByteArray = data.reversedArray()
}

object OfficialScheme : SchemeCheck {
    override fun request(request: JsonObject) = TdScheme.checkRequest(request)
    override fun update(update: JsonObject) = TdScheme.checkUpdate(update)
    override fun answer(function: String, answer: JsonObject) = TdScheme.checkAnswer(function, answer)
}

/** Часы, которые идут в тридцать раз быстрее: то, что приложение ждёт минутами, тест ждёт секундами. */
class FastClock : () -> Instant {
    private val origin = Instant.now()
    private val start = System.nanoTime()
    override fun invoke(): Instant = origin.plusNanos((System.nanoTime() - start) * 30)
}

class BytesSource(override val name: String, private val data: ByteArray, override val size: Long = data.size.toLong()) : Source {
    override fun open() = ByteArrayInputStream(data)
}

/** Телефон с приложением: своя папка, а сервер общий. */
class Device(private val cloud: FakeCloud, val folder: File, private val clock: FastClock) {
    lateinit var td: FakeTdlib
        private set
    lateinit var engine: Engine
        private set
    private lateinit var scope: CoroutineScope
    private val started = mutableListOf<FakeTdlib>()

    /**
     * @param ready дождаться входа. Без связи его не будет.
     * @param keys ключи Telegram уже введены.
     */
    suspend fun start(ready: Boolean = true, keys: Boolean = true) {
        td = FakeTdlib(cloud, OfficialScheme).also { started += it }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        engine = Engine(folder, td, ReversingCipher, ReversingCipher, DeviceInfo("Телефон", "Android", "1.0"), { facts(it.name) }, scope, clock, partSize = 3_000_000, cost = PasswordCost(8 * 1024, 1, 1), haste = 30)
        if (keys) engine.secrets.update { it.copy(apiId = 1, apiHash = "a") }
        engine.start()
        if (ready) withTimeout(10_000) { engine.account.state.first { it is SignIn.Ready } }
    }

    /** Внезапная смерть приложения: в памяти телефона остаётся ровно то, что было записано к этому мигу. */
    suspend fun crash() {
        td.kill()
        scope.coroutineContext.job.cancelAndJoin()
    }

    suspend fun connect(chat: FakeChat) = engine.connect(engine.chats.find(chat.chatId)!!)

    fun archive(chat: FakeChat): Archive = engine.catalog.find(chat.chatId)!!
    fun item(chat: FakeChat, name: String): ItemCard? = engine.catalog.find(chat.chatId)?.items?.values?.map { it.card }?.firstOrNull { it.name == name }
    fun read(chat: FakeChat, item: ItemCard): ByteArray = engine.originals.open(chat.chatId, item).use { it.readAll() }

    suspend fun pack(chat: FakeChat, name: String, data: ByteArray, category: String = "", comment: String = ""): PackResult {
        val key = engine.lock.lease()!!
        try {
            return engine.packer.pack(key, chat.chatId, BytesSource(name, data), facts(name), Draft(name, category, comment), engine.twins.remember())
        } finally {
            key.erase()
        }
    }

    suspend fun finish() {
        if (::scope.isInitialized) scope.coroutineContext.job.cancelAndJoin()
        started.forEach { td -> td.mismatch?.let { throw it } }
    }

    companion object {
        const val PASSWORD = "пароль этого телефона"
        val THUMB = "ОТКРЫТАЯ МИНИАТЮРА".toByteArray()

        fun facts(name: String) = when (name.substringAfterLast('.')) {
            "jpg" -> Facts(ItemType.PHOTO, "image/jpeg", 4000, 3000, thumb = THUMB)
            "mp4" -> Facts(ItemType.VIDEO, "video/mp4", 1920, 1080, 12.5, thumb = THUMB)
            else -> Facts()
        }
    }
}

/** Сервер и любое число устройств. Всё лежит во временной папке и исчезает вместе с тестом. */
abstract class Lab {
    private val clock = FastClock()
    private val devices = mutableListOf<Device>()
    protected val home: File = Files.createTempDirectory("safe-").toFile()
    protected val cloud = FakeCloud(File(home, "server"), clock).apply { signedIn = true }

    @After
    fun clean() {
        runBlocking { devices.forEach { it.finish() } }
        home.deleteRecursively()
    }

    protected suspend fun newDevice(name: String = "телефон", server: FakeCloud = cloud, keys: Boolean = true) = Device(server, File(home, name), clock).also {
        devices += it
        it.start(ready = keys, keys = keys)
    }

    protected suspend fun newArchive(): Pair<Device, FakeChat> {
        val chat = cloud.addChat("Мой архив")
        val device = newDevice()
        device.engine.lock.create(Device.PASSWORD)
        until("каталог открыт") { device.engine.catalog.state.value != null }
        device.connect(chat)
        return device to chat
    }

    protected suspend fun second(key: String, password: String, name: String = "второй телефон"): Device = newDevice(name).also {
        assertTrue(it.engine.lock.import(key, password, Device.PASSWORD))
        until("каталог открыт") { it.engine.catalog.state.value != null }
    }

    protected suspend fun packed(device: Device, chat: FakeChat, name: String, size: Int = 200_000, category: String = "", comment: String = ""): ItemCard =
        (device.pack(chat, name, content(name, size), category, comment) as PackResult.Packed).item

    protected suspend fun sent(device: Device) = until("очередь отправлена") { device.engine.outbox.items.isEmpty() }

    protected suspend fun until(what: String, seconds: Int = 15, ready: () -> Boolean) {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (!ready()) {
            if (System.nanoTime() > end) fail("Не дождались: $what")
            delay(10)
        }
    }

    companion object {
        /** Узнаваемое содержимое: по нему видно, если в память телефона или на сервер попало что-то открытое. */
        fun content(name: String, size: Int): ByteArray {
            val line = "СОВЕРШЕННО ОТКРЫТЫЕ ДАННЫЕ $name ".toByteArray()
            return ByteArray(size) { i -> if (i % 1000 == 0) (i / 1000).toByte() else line[i % line.size] }
        }
    }
}
