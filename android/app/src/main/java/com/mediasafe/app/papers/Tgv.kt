package com.mediasafe.app.papers

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Picture
import android.graphics.RectF
import androidx.core.graphics.PathParser
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.SAXException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream
import javax.xml.parsers.DocumentBuilderFactory

/** Рисунок узора и лист, на котором он нарисован. Листы ложатся рядом, как плитка. */
class PatternDrawing(val drawing: Picture, val width: Float, val height: Float)

/** Читает узоры Telegram в формате TGV: это сжатый SVG, в котором разрешены только простые фигуры. */
object Tgv {
    /** Настоящие узоры весят до пары мегабайт. Больше — это уже не узор. */
    private const val LARGEST = 24 shl 20

    fun isPacked(data: ByteArray) = data.size > 2 && data[0] == 0x1F.toByte() && data[1] == 0x8B.toByte()

    /** Null, если это не узор или он испорчен. */
    fun read(data: ByteArray): PatternDrawing? = try {
        val plain = ByteArrayOutputStream()
        GZIPInputStream(ByteArrayInputStream(data)).use { packed ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = packed.read(buffer)
                if (read < 0) break
                plain.write(buffer, 0, read)
                if (plain.size() > LARGEST) throw IOException("too big")
            }
        }
        // Файл приходит извне, поэтому никаких внешних ссылок.
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().apply { setEntityResolver { _, _ -> org.xml.sax.InputSource(java.io.StringReader("")) } }.parse(ByteArrayInputStream(plain.toByteArray()))
        Sheet(document.documentElement).draw()
    } catch (_: IOException) {
        null
    } catch (_: SAXException) {
        null
    } catch (_: RuntimeException) {
        // Рисунок приходит извне и может оказаться каким угодно. Приложение из-за него упасть не должно.
        null
    }

    /**
     * Флаги дуг в сжатых рисунках пишутся слитно: «0 11.1 0» значит «0 1 1 .1 0». Система такой записи не понимает,
     * поэтому числа сначала разделяются пробелами.
     */
    fun spaced(path: String): String {
        val plain = StringBuilder()
        var at = 0
        var command = ' '
        var count = 0
        while (at < path.length) {
            val letter = path[at]
            when {
                letter == ',' || letter.isWhitespace() -> at++
                letter.isLetter() -> {
                    plain.append(letter)
                    command = letter
                    count = 0
                    at++
                }
                (command == 'a' || command == 'A') && count++ % 7 in 3..4 -> {
                    plain.append(letter).append(' ')
                    at++
                }
                else -> {
                    val number = requireNotNull(figure.matchAt(path, at)) { "Не число" }
                    if (command != 'a' && command != 'A') count++
                    plain.append(number.value).append(' ')
                    at = number.range.last + 1
                }
            }
        }
        return plain.toString()
    }

    private val figure = Regex("""[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?""")
    private val rule = Regex("""([^{}]+)\{([^}]*)\}""")
    private val step = Regex("""(\w+)\s*\(([^)]*)\)""")
    private fun numbers(text: String) = figure.findAll(text).map { it.value.toFloat() }.toList()
    private fun number(text: String?, otherwise: Float) = text?.let { figure.find(it)?.value?.toFloat() } ?: otherwise
    private fun declarations(text: String) = text.split(';').map { it.split(':', limit = 2) }.filter { it.size == 2 }.associate { it[0].trim() to it[1].trim() }

    private val Node.children get() = (0 until childNodes.length).map(childNodes::item).filterIsInstance<Element>()
    private val Element.title get() = tagName.substringAfter(':')

    private class Sheet(private val root: Element) {
        private val classes = HashMap<String, Map<String, String>>()

        fun draw(): PatternDrawing? {
            val styles = root.getElementsByTagName("style")
            for (i in 0 until styles.length) for (match in rule.findAll(styles.item(i).textContent)) for (name in match.groupValues[1].split(',')) classes[name.trim().trimStart('.')] = declarations(match.groupValues[2])
            val box = numbers(root.getAttribute("viewBox")).takeIf { it.size == 4 } ?: listOf(0f, 0f, number(root.getAttribute("width"), 0f), number(root.getAttribute("height"), 0f))
            val (left, top, width, height) = box
            if (width < 1 || height < 1) return null
            val picture = Picture()
            picture.beginRecording(width.toInt(), height.toInt()).apply {
                translate(-left, -top)
                clipRect(left, top, left + width, top + height)
                add(this, root, emptyMap())
            }
            picture.endRecording()
            return PatternDrawing(picture, width, height)
        }

        private fun add(canvas: Canvas, parent: Element, inherited: Map<String, String>) {
            for (item in parent.children) {
                val name = item.title
                if (name in setOf("defs", "style", "title", "desc", "metadata")) continue
                val own = styleOf(item)
                if (own["display"] == "none") continue
                val opacity = number(own["opacity"], 1f).coerceIn(0f, 1f)
                val before = if (opacity < 1) canvas.saveLayerAlpha(null, (opacity * 255).toInt()) else canvas.save()
                transformOf(item.getAttribute("transform"))?.let(canvas::concat)
                val style = inherited + own
                if (name == "g" || name == "svg") add(canvas, item, style) else shapeOf(name, item, style)?.let { paint(canvas, it, style) }
                canvas.restoreToCount(before)
            }
        }

        private fun paint(canvas: Canvas, shape: Path, style: Map<String, String>) {
            colorOf(style["fill"] ?: "black", style["fill-opacity"])?.let { fill -> canvas.drawPath(shape, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }) }
            colorOf(style["stroke"] ?: "none", style["stroke-opacity"])?.let { stroke ->
                canvas.drawPath(shape, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    this.style = Paint.Style.STROKE
                    color = stroke
                    strokeWidth = number(style["stroke-width"], 1f)
                    strokeCap = when (style["stroke-linecap"]) { "round" -> Paint.Cap.ROUND; "square" -> Paint.Cap.SQUARE; else -> Paint.Cap.BUTT }
                    strokeJoin = when (style["stroke-linejoin"]) { "round" -> Paint.Join.ROUND; "bevel" -> Paint.Join.BEVEL; else -> Paint.Join.MITER }
                    strokeMiter = number(style["stroke-miterlimit"], 4f).coerceAtLeast(1f)
                })
            }
        }

        private fun colorOf(text: String, opacity: String?): Int? {
            if (text == "none" || text == "transparent" || text.startsWith("url")) return null
            val shade = when {
                text.startsWith("rgb") -> numbers(text).let { if (it.size < 3) Color.BLACK else Color.rgb(it[0].toInt().coerceIn(0, 255), it[1].toInt().coerceIn(0, 255), it[2].toInt().coerceIn(0, 255)) }
                text == "currentColor" -> Color.BLACK
                text.length == 4 && text[0] == '#' -> Color.parseColor("#" + text.drop(1).map { "$it$it" }.joinToString(""))
                else -> Color.parseColor(text)
            }
            return (shade and 0xFFFFFF) or ((number(opacity, 1f).coerceIn(0f, 1f) * 255).toInt() shl 24)
        }

        private fun shapeOf(name: String, item: Element, style: Map<String, String>): Path? {
            fun at(attribute: String) = number(item.getAttribute(attribute), 0f)
            val path = when (name) {
                "path" -> item.getAttribute("d").takeIf { it.isNotBlank() }?.let { PathParser.createPathFromPathData(spaced(it)) }
                "rect" -> Path().apply {
                    val (rx, ry) = at("rx") to at("ry")
                    addRoundRect(RectF(at("x"), at("y"), at("x") + at("width"), at("y") + at("height")), if (rx > 0) rx else ry, if (ry > 0) ry else rx, Path.Direction.CW)
                }
                "circle" -> Path().apply { addCircle(at("cx"), at("cy"), at("r"), Path.Direction.CW) }
                "ellipse" -> Path().apply { addOval(RectF(at("cx") - at("rx"), at("cy") - at("ry"), at("cx") + at("rx"), at("cy") + at("ry")), Path.Direction.CW) }
                "line" -> Path().apply {
                    moveTo(at("x1"), at("y1"))
                    lineTo(at("x2"), at("y2"))
                }
                "polyline", "polygon" -> numbers(item.getAttribute("points")).chunked(2).filter { it.size == 2 }.takeIf { it.size > 1 }?.let { points ->
                    Path().apply {
                        moveTo(points[0][0], points[0][1])
                        points.drop(1).forEach { (x, y) -> lineTo(x, y) }
                        if (name == "polygon") close()
                    }
                }
                else -> null
            }
            if (style["fill-rule"] == "evenodd") path?.fillType = Path.FillType.EVEN_ODD
            return path
        }

        private fun transformOf(text: String): Matrix? {
            if (text.isBlank()) return null
            val whole = Matrix()
            for (match in step.findAll(text)) {
                val at = numbers(match.groupValues[2])
                val next = Matrix()
                when (match.groupValues[1]) {
                    "translate" -> next.setTranslate(at[0], at.getOrElse(1) { 0f })
                    "scale" -> next.setScale(at[0], at.getOrElse(1) { at[0] })
                    "rotate" -> if (at.size == 3) next.setRotate(at[0], at[1], at[2]) else next.setRotate(at[0])
                    "skewX" -> next.setSkew(kotlin.math.tan(Math.toRadians(at[0].toDouble())).toFloat(), 0f)
                    "skewY" -> next.setSkew(0f, kotlin.math.tan(Math.toRadians(at[0].toDouble())).toFloat())
                    "matrix" -> if (at.size == 6) next.setValues(floatArrayOf(at[0], at[2], at[4], at[1], at[3], at[5], 0f, 0f, 1f))
                }
                whole.preConcat(next)
            }
            return whole
        }

        /** Свойства самой фигуры: сначала записанные прямо в ней, поверх них из таблицы стилей и из style. */
        private fun styleOf(item: Element): Map<String, String> {
            val style = HashMap<String, String>()
            for (i in 0 until item.attributes.length) item.attributes.item(i).let { if (it.nodeName !in setOf("style", "class", "d", "transform", "points")) style[it.nodeName] = it.nodeValue.trim() }
            for (name in item.getAttribute("class").split(' ')) classes[name]?.let(style::putAll)
            style += declarations(item.getAttribute("style"))
            return style
        }
    }
}
