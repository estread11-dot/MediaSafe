package com.mediasafe.app.telegram

import com.mediasafe.app.papers.Ink
import com.mediasafe.app.papers.Paper
import com.mediasafe.app.papers.PaperKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Обои, которые Telegram предлагает этому аккаунту. Права на картинки принадлежат Telegram и их авторам,
 * поэтому вместе с приложением они не распространяются: каждый получает их сам, через официальный API.
 */
class Backgrounds(private val td: TdClient, private val depot: Depot, account: Account, scope: CoroutineScope) {
    private class Files(val full: Long, val small: Long)

    private val files = ConcurrentHashMap<String, Files>()

    init {
        // Номера файлов живут до закрытия сеанса: в следующем под ними окажутся другие файлы.
        scope.launch { account.state.collect { if (it !is SignIn.Ready) files.clear() } }
    }

    suspend fun list(): List<Paper> = td.call("getInstalledBackgrounds") { put("for_dark_theme", false) }.list("backgrounds").mapNotNull(::read).distinct()

    /** Обои по имени. Null, если таких нет. */
    suspend fun find(name: String): Paper? = try {
        read(td.call("searchBackground") { put("name", name) })
    } catch (e: TdError) {
        if (e.code == 400 || e.code == 404) null else throw e
    }

    /** Скачивает рисунок обоев или его маленькую картинку. Null, если её у Telegram нет. */
    suspend fun download(paper: Paper, small: Boolean): ByteArray? {
        val known = files[paper.id] ?: find(paper.id)?.let { files[paper.id] } ?: return null
        val file = if (small) known.small else known.full
        return if (file == 0L) null else depot.download(file)
    }

    private fun read(item: JsonObject): Paper? {
        val type = item.obj("type") ?: return null
        val name = item.string("name")
        val dark = item.bool("is_dark")
        val paper = when (type.type) {
            "backgroundTypeWallpaper" -> Paper(name, PaperKind.IMAGE, isDark = dark, blur = type.bool("is_blurred"))
            "backgroundTypePattern" -> filled(Paper(name, PaperKind.PATTERN, isDark = dark, ink = if (type.bool("is_inverted")) Ink.GLOW else Ink.DARKER, intensity = abs(type.long("intensity").toInt())), type)
            "backgroundTypeFill" -> return filled(Paper(name, PaperKind.FILL, isDark = dark), type)
            else -> return null
        }
        val document = item.obj("document")
        val full = document?.obj("document")
        if (name.isEmpty() || full == null) return null
        files[name] = Files(full.long("id"), document.obj("thumbnail")?.obj("file")?.long("id") ?: 0)
        return paper
    }

    private fun filled(paper: Paper, type: JsonObject): Paper {
        val fill = type.obj("fill") ?: return paper
        fun color(name: String) = fill.long(name).toInt()
        return when (fill.type) {
            "backgroundFillSolid" -> paper.copy(colors = Paper.colorsOf(listOf(color("color"))))
            "backgroundFillGradient" -> paper.copy(colors = Paper.colorsOf(listOf(color("top_color"), color("bottom_color"))), angle = color("rotation_angle"))
            "backgroundFillFreeformGradient" -> paper.copy(colors = Paper.colorsOf((fill["colors"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.longOrNull?.toInt() }))
            else -> paper
        }
    }

    companion object {
        /** Под этим именем в Telegram лежит классический узор с животными и рисунками. */
        const val CLASSIC = "fqv01SQemVIBAAAApND8LDRUhRU"
    }
}
