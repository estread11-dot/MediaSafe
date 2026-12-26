package com.mediasafe.app.papers

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.mediasafe.app.media.PhotoUnreadableException
import com.mediasafe.app.media.Photos
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Нарисованный фон и его средний цвет: к нему подбираются плашки с датой. */
class Painted(val picture: ImageBitmap, val tone: Color)

/** Рисует фон готовой картинкой точно под нужный размер. При прокрутке рисовать уже нечего. */
object PaperPainter {
    /** Перелив считается в узлах редкой сетки, между ними цвет меняется плавно. */
    private const val CELLS = 48

    /** Где на листе лежат цвета свободного перелива. Как в Telegram, чтобы обои выглядели привычно. */
    private val spots = listOf(0.80f to 0.10f, 0.35f to 0.25f, 0.20f to 0.90f, 0.65f to 0.75f)

    /** Лёгкая рябь меньше одного оттенка: без неё на плавном переливе видны полосы. */
    private const val NOISE = 64
    private val noise = FloatArray(NOISE * NOISE) { i -> part(52.9829189f * part(0.06711056f * (i % NOISE) + 0.00583715f * (i / NOISE))) }
    private val turn = Mutex()
    private var lastPattern: Pair<PaperFile, PatternDrawing>? = null

    /** Null, если рисовать нечего: картинку стёрли или она испорчена. */
    suspend fun paint(view: PaperView, width: Int, height: Int): Painted? = withContext(Dispatchers.Default) {
        turn.withLock {
            val pixels = when (view.paper.kind) {
                PaperKind.OWN -> return@withLock null
                PaperKind.IMAGE -> photo(view, width, height) ?: return@withLock null
                else -> drawn(view, width, height)
            }
            Painted(Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888).asImageBitmap(), toneOf(pixels))
        }
    }

    suspend fun canRead(view: PaperView): Boolean = withContext(Dispatchers.Default) {
        turn.withLock { if (view.paper.kind == PaperKind.IMAGE) view.file?.read()?.let(Photos::look) != null else patternFrom(view.file!!) != null }
    }

    private suspend fun drawn(view: PaperView, width: Int, height: Int): IntArray {
        val paper = view.paper
        val fill = fill(paper)
        val pattern = if (paper.kind == PaperKind.PATTERN) view.file?.let(::patternFrom) else null
        // Лист узора занимает всю высоту экрана и расходится от середины, как в Telegram.
        val tile = pattern?.let { max(1, (height * it.width / it.height).roundToInt()) } ?: 0
        val ink = pattern?.let { ink(it, tile, height) }
        val shift = if (tile == 0) 0 else tile - Math.floorMod((width - tile) / 2, tile)
        val strength = paper.intensity.coerceIn(0, 100) / 100f
        val pixels = IntArray(width * height)
        coroutineScope {
            (0 until height).chunked((height + LINES - 1) / LINES).map { rows ->
                async {
                    val line = FloatArray((CELLS + 1) * 3)
                    for (y in rows) {
                        val down = (y + 0.5f) / height * CELLS
                        val above = min(down.toInt(), CELLS - 1)
                        val start = above * (CELLS + 1) * 3
                        for (i in line.indices) line[i] = mix(fill[start + i], fill[start + line.size + i], down - above)
                        for (x in 0 until width) {
                            val right = (x + 0.5f) / width * CELLS
                            val before = min(right.toInt(), CELLS - 1)
                            val touch = if (ink == null) 0f else ink[y * tile + (x + shift) % tile] * strength
                            var color = 0
                            for (channel in 0..2) {
                                val plain = mix(line[before * 3 + channel], line[before * 3 + 3 + channel], right - before)
                                val value = when {
                                    ink == null -> plain
                                    paper.ink == Ink.DARKER -> plain - plain * (1 - plain) * touch
                                    paper.ink == Ink.LIGHTER -> plain + (1 - plain) * touch
                                    else -> plain * touch
                                }
                                color = color shl 8 or (value * 255 + noise[y % NOISE * NOISE + x % NOISE]).toInt().coerceIn(0, 255)
                            }
                            pixels[y * width + x] = color or OPAQUE
                        }
                    }
                }
            }.awaitAll()
        }
        return pixels
    }

    private fun fill(paper: Paper): FloatArray {
        val colors = paper.palette.map { floatArrayOf((it shr 16 and 255) / 255f, (it shr 8 and 255) / 255f, (it and 255) / 255f) }.ifEmpty { listOf(FloatArray(3) { if (paper.isDark) 0.12f else 1f }) }
        val fill = FloatArray((CELLS + 1) * (CELLS + 1) * 3)
        for (y in 0..CELLS) for (x in 0..CELLS) {
            val color = if (colors.size > 2 && paper.colors != Paper.GRAPHITE) free(colors, x / CELLS.toFloat(), y / CELLS.toFloat()) else straight(colors, x / CELLS.toFloat(), y / CELLS.toFloat(), paper.angle)
            color.copyInto(fill, (y * (CELLS + 1) + x) * 3)
        }
        return fill
    }

    /** Переход вдоль прямой: сверху вниз и дальше по часовой стрелке через каждые 45 градусов. */
    private fun straight(colors: List<FloatArray>, x: Float, y: Float, angle: Int): FloatArray {
        if (colors.size == 1) return colors[0]
        val way = when (Math.floorMod(angle, 360) / 45) {
            0 -> y
            1 -> (1 - x + y) / 2
            2 -> 1 - x
            3 -> (2 - x - y) / 2
            4 -> 1 - y
            5 -> (1 + x - y) / 2
            6 -> x
            else -> (x + y) / 2
        } * (colors.size - 1)
        val index = way.toInt().coerceIn(0, colors.size - 2)
        return FloatArray(3) { mix(colors[index][it], colors[index + 1][it], way - index) }
    }

    /** Свободный перелив: каждый цвет тем заметнее, чем ближе точка к его месту. К краям всё слегка закручено. */
    private fun free(colors: List<FloatArray>, x: Float, y: Float): FloatArray {
        val (dx, dy) = x - 0.5f to y - 0.5f
        val turn = 0.784f * (dx * dx + dy * dy)
        val px = (0.5f + dx * cos(turn) - dy * sin(turn)).coerceIn(0f, 1f)
        val py = (0.5f + dx * sin(turn) + dy * cos(turn)).coerceIn(0f, 1f)
        val sum = FloatArray(3)
        var weights = 0f
        for (i in 0 until min(colors.size, spots.size)) {
            val (sx, sy) = spots[i]
            val weight = max(0f, 0.9f - sqrt((px - sx).pow(2) + (py - sy).pow(2))).pow(4) + 1e-6f
            for (channel in 0..2) sum[channel] += colors[i][channel] * weight
            weights += weight
        }
        return FloatArray(3) { sum[it] / weights }
    }

    /** Лист узора: насколько плотно закрашена каждая точка, от нуля до единицы. */
    private fun ink(pattern: PatternDrawing, width: Int, height: Int): FloatArray {
        val sheet = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(sheet).apply { scale(width / pattern.width, height / pattern.height) }.drawPicture(pattern.drawing)
        val pixels = IntArray(width * height).also { sheet.getPixels(it, 0, width, 0, 0, width, height) }
        sheet.recycle()
        // Узор рисуют чёрным. Чем светлее точка, тем слабее линия, а белое — это просвет.
        return FloatArray(pixels.size) { i ->
            val pixel = pixels[i]
            val alpha = (pixel ushr 24) / 255f
            alpha * (1 - (0.299f * (pixel shr 16 and 255) + 0.587f * (pixel shr 8 and 255) + 0.114f * (pixel and 255)) / 255)
        }
    }

    private fun patternFrom(file: PaperFile): PatternDrawing? {
        lastPattern?.let { (known, pattern) -> if (known == file) return pattern }
        val data = file.read() ?: return null
        val pattern = if (Tgv.isPacked(data)) Tgv.read(data) else decode(data)?.let { picture ->
            val drawing = android.graphics.Picture()
            drawing.beginRecording(picture.width, picture.height).drawBitmap(picture, 0f, 0f, null)
            drawing.endRecording()
            PatternDrawing(drawing, picture.width.toFloat(), picture.height.toFloat())
        }
        // Неудачу не запоминаем: файл могут скачать заново.
        if (pattern != null) lastPattern = file to pattern
        return pattern
    }

    private fun decode(data: ByteArray, side: Int = 0): Bitmap? = try {
        Photos.open(data, side)
    } catch (_: PhotoUnreadableException) {
        null
    }

    private fun photo(view: PaperView, width: Int, height: Int): IntArray? {
        val whole = view.file?.read()?.let { decode(it, max(width, height) * 2) } ?: return null
        val photo = if (view.paper.blur) blurred(whole) else whole
        // Картинка закрывает всю ленту, лишнее по краям обрезается поровну.
        val cover = max(width.toFloat() / photo.width, height.toFloat() / photo.height)
        val sheet = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(sheet).apply { drawColor(android.graphics.Color.WHITE) }.drawBitmap(photo, Matrix().apply {
            setScale(cover, cover)
            postTranslate((width - photo.width * cover) / 2, (height - photo.height * cover) / 2)
        }, Paint(Paint.FILTER_BITMAP_FLAG))
        return IntArray(width * height).also { sheet.getPixels(it, 0, width, 0, 0, width, height) }
    }

    /** Размытие по описанию Telegram: картинка уменьшается до 450 точек, каждая точка усредняется с соседними на 12 в каждую сторону. */
    private fun blurred(photo: Bitmap): Bitmap {
        val small = Photos.shrink(photo, 450)
        val (width, height) = small.width to small.height
        val source = IntArray(width * height).also { small.getPixels(it, 0, width, 0, 0, width, height) }
        val across = IntArray(source.size)
        for (y in 0 until height) average(source, across, y * width, 1, width)
        for (x in 0 until width) average(across, source, x, width, height)
        return Bitmap.createBitmap(source, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun average(from: IntArray, to: IntArray, start: Int, step: Int, count: Int) {
        val sums = IntArray(3)
        fun add(i: Int, sign: Int) {
            val pixel = from[start + i.coerceIn(0, count - 1) * step]
            for (channel in 0..2) sums[channel] += sign * (pixel shr (16 - 8 * channel) and 255)
        }
        for (i in -REACH..REACH) add(i, 1)
        for (i in 0 until count) {
            to[start + i * step] = OPAQUE or (sums[0] / WINDOW shl 16) or (sums[1] / WINDOW shl 8) or (sums[2] / WINDOW)
            add(i + REACH + 1, 1)
            add(i - REACH, -1)
        }
    }

    private fun toneOf(pixels: IntArray): Color {
        val sums = LongArray(3)
        for (i in pixels.indices step STEP) for (channel in 0..2) sums[channel] += (pixels[i] shr (16 - 8 * channel) and 255).toLong()
        val count = (pixels.size + STEP - 1) / STEP
        return Color((sums[0] / count).toInt(), (sums[1] / count).toInt(), (sums[2] / count).toInt())
    }

    private fun mix(from: Float, to: Float, share: Float) = from + (to - from) * share
    private fun part(value: Float) = value - floor(value)

    private const val OPAQUE = 0xFF000000.toInt()
    private const val LINES = 8
    private const val REACH = 12
    private const val WINDOW = 2 * REACH + 1
    private const val STEP = 97
}
