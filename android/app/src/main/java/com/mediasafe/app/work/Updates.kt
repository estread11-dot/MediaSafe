package com.mediasafe.app.work

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Один файл выпуска. */
@Serializable
data class ReleaseFile(val file: String = "", val size: Long = 0, val sha256: String = "", val code: Int = 0)

/** Новая версия и что в ней нового. */
@Serializable
data class Release(val version: String = "", val notes: List<String> = emptyList(), val android: ReleaseFile? = null) {
    /** Ноль в конце номера ни о чём не говорит: «1.7», а не «1.7.0». */
    val number: String get() = if (version.count { it == '.' } == 2) version.removeSuffix(".0") else version
}

/** Описание выпуска в том виде, в котором оно лежит в сети: само описание и подпись под ним. */
@Serializable
private data class SignedRelease(val release: String, val signature: String)

/** Обновление подделано, испорчено или предназначено не для этого приложения. */
class UpdateBrokenException : IOException("Обновление не прошло проверку")

/** Страницы выпусков нет, или она закрыта. */
class PageClosedException : IOException("404")

/** Сеть: настоящая или учебная. */
fun interface Web {
    /** @throws PageClosedException такой страницы нет. */
    fun open(address: String): InputStream
}

/**
 * Узнаёт о новых версиях и скачивает их. Описание выпуска подписано ключом, который есть только у того, кто собирает
 * приложение, поэтому чужое обновление не встанет, даже если кто-то подменит файлы на GitHub. Ставит обновление сам
 * Android, и только когда пользователь согласится.
 *
 * @param folder куда скачивать. Старое из неё стирается.
 * @param current номер этой сборки.
 * @param key открытая половина ключа, которым подписаны выпуски.
 */
class Updates(private val folder: File, private val current: Int, private val web: Web, private val key: String = OWN_KEY) {
    private val _found = MutableStateFlow<Release?>(null)

    /** Новая версия. Null, если её нет или о ней ещё не узнали. */
    val found: StateFlow<Release?> = _found.asStateFlow()

    /**
     * Узнаёт, вышла ли новая версия. Null, если новее этой ничего нет.
     * @throws IOException нет связи, страница закрыта или описание подделано.
     */
    suspend fun check(): Release? = withContext(Dispatchers.IO) {
        val note = web.open("$PAGE/latest/download/update.json").use { it.readNBytesUpTo(LARGEST_NOTE) }
        open(note).takeIf { (it.android?.code ?: 0) > current }.also { _found.value = it }
    }

    private fun InputStream.readNBytesUpTo(most: Int): ByteArray {
        val data = ByteArray(most)
        var size = 0
        while (size < most) size += read(data, size, most - size).also { if (it < 0) return data.copyOf(size) }
        return data
    }

    /** Проверяет подпись и читает описание. */
    private fun open(note: ByteArray): Release = try {
        val signed = Lenient.decodeFromString<SignedRelease>(String(note))
        val release = Base64.getDecoder().decode(signed.release)
        val own = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(key)))
        val good = Signature.getInstance("SHA256withECDSA").apply { initVerify(own) }.apply { update(release) }.verify(Base64.getDecoder().decode(signed.signature))
        if (!good) throw UpdateBrokenException()
        Lenient.decodeFromString<Release>(String(release))
    } catch (_: IllegalArgumentException) {
        throw UpdateBrokenException()
    } catch (_: GeneralSecurityException) {
        throw UpdateBrokenException()
    }

    /**
     * Скачивает приложение и сверяет его с подписанным описанием.
     * @throws UpdateBrokenException скачалось не то, что обещано. Файл стёрт.
     */
    suspend fun download(release: Release, progress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        val wanted = release.android ?: throw UpdateBrokenException()
        if (wanted.size !in 1..LARGEST || !PLAIN.matches(wanted.file) || !PLAIN.matches(release.version)) throw UpdateBrokenException()
        val file = File(folder, wanted.file)
        // Уже скачано, но в прошлый раз от установки отказались.
        if (file.length() == wanted.size && file.inputStream().use { source -> digest(source) { } }.equals(wanted.sha256, ignoreCase = true)) return@withContext file.also { progress(1f) }
        sweep()
        folder.mkdirs()
        try {
            var done = 0L
            val hash = web.open("$PAGE/download/v${release.version}/${wanted.file}").use { source ->
                file.outputStream().use { target ->
                    digest(source) { piece ->
                        done += piece.size
                        if (done > wanted.size) throw UpdateBrokenException()
                        target.write(piece)
                        progress(done.toFloat() / wanted.size)
                    }
                }
            }
            if (done != wanted.size || !hash.equals(wanted.sha256, ignoreCase = true)) throw UpdateBrokenException()
            file
        } catch (e: Exception) {
            sweep()
            throw e
        }
    }

    /** Читает до конца, отдавая по куску, и считает отпечаток. */
    private suspend fun digest(source: InputStream, take: (ByteArray) -> Unit): String {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1 shl 16)
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = source.read(buffer)
            if (read < 0) return hash.digest().joinToString("") { "%02x".format(it) }
            hash.update(buffer, 0, read)
            take(buffer.copyOf(read))
        }
    }

    /** Стирает прежние. */
    fun sweep() {
        folder.deleteRecursively()
    }

    companion object {
        const val PAGE = "https://github.com/estread11-dot/MediaSafe/releases"
        const val OWN_KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEolsjKgWBFLYRMcJ0O8swbn+55FfTciP00undZfheM0gFIS7iOfxl0RoyZCnDPkxNp6aNje2KveATu8P9SGMMMg=="
        private const val LARGEST_NOTE = 256 shl 10
        private const val LARGEST = 1L shl 30
        private val PLAIN = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
        private val Lenient = Json { ignoreUnknownKeys = true }
    }
}
