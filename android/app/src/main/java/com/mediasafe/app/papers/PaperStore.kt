package com.mediasafe.app.papers

import com.mediasafe.app.storage.DeviceCipher
import com.mediasafe.app.storage.SafeFile
import com.mediasafe.app.vault.DocName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

/**
 * Что Telegram предложил в прошлый раз.
 *
 * @param classic классический светлый узор. Null, пока Telegram его не прислал.
 */
@Serializable
data class PaperOffer(val classic: Paper? = null, val papers: List<Paper> = emptyList())

/** Фоны на телефоне: список, маленькие картинки для галереи и сами рисунки. Всё, что здесь лежит, видно и без интернета. */
class PaperStore(folder: File, private val cipher: DeviceCipher) {
    private val list = File(folder, "list.json")
    private val offered = File(folder, "telegram")
    private val own = File(folder, "mine")

    @Volatile
    var offer: PaperOffer = read()
        private set

    /** Картинки пользователя, новые первыми. */
    val mine: List<Paper> get() = own.listFiles().orEmpty().filter { it.name.endsWith(SEALED) }.sortedByDescending { it.lastModified() }.map { Paper(it.name.removeSuffix(SEALED), PaperKind.IMAGE, mine = true) }

    fun remember(offer: PaperOffer) {
        this.offer = offer
        SafeFile.write(list, Json.encodeToString(offer).toByteArray())
    }

    /** Файл с рисунком или null, если его на телефоне нет. */
    fun fileOf(paper: Paper, small: Boolean = false): PaperFile? = pathOf(paper, small).takeIf { it.exists() }?.let { PaperFile(it, if (paper.mine) cipher else null) }

    fun keep(paper: Paper, content: ByteArray, small: Boolean): PaperFile = pathOf(paper, small).let { path ->
        SafeFile.write(path, content)
        PaperFile(path)
    }

    fun drop(paper: Paper) {
        pathOf(paper, small = false).delete()
    }

    /** Оставляет у себя зашифрованную копию картинки: с исходным файлом потом может случиться что угодно. */
    fun add(picture: ByteArray): Paper = Paper(DocName.newId(), PaperKind.IMAGE, mine = true).also { SafeFile.write(pathOf(it, small = false), cipher.protect(picture)) }

    /** Имена приходят извне, поэтому в названия файлов попадают только их отпечатки. */
    private fun pathOf(paper: Paper, small: Boolean) = if (paper.mine) File(own, File(paper.id).name + SEALED)
    else File(offered, MessageDigest.getInstance("SHA-256").digest(paper.id.toByteArray()).take(16).joinToString("") { "%02x".format(it) } + if (small) ".small" else "")

    private fun read(): PaperOffer = SafeFile.read(list)?.let {
        try {
            lenient.decodeFromString<PaperOffer>(String(it))
        } catch (_: IllegalArgumentException) {
            // Список испортился. Telegram пришлёт его снова.
            null
        }
    } ?: PaperOffer()

    private companion object {
        const val SEALED = ".bin"
        val lenient = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    }
}
