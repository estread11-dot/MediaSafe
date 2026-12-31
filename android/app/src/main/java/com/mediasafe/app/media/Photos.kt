package com.mediasafe.app.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Android не умеет открывать такую картинку, или файл испорчен. */
class PhotoUnreadableException : IOException("Картинка не открывается")

/** Читает снимки прямо из памяти и ставит их правильной стороной вверх. */
object Photos {
    /** Больше точек в память не берём: такая картинка заняла бы сотни мегабайт. */
    private const val MOST_PIXELS = 24_000_000.0

    class About(val width: Int, val height: Int, val orientation: Int, val taken: OffsetDateTime?) {
        private val turned get() = orientation in 5..8
        val uprightWidth get() = if (turned) height else width
        val uprightHeight get() = if (turned) width else height
    }

    /** Null, если это не картинка. */
    fun look(data: ByteArray): About? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        val exif = try {
            ExifInterface(ByteArrayInputStream(data))
        } catch (_: IOException) {
            null
        }
        return About(options.outWidth, options.outHeight, exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)?.takeIf { it in 1..8 } ?: 1, exif?.let(::takenAt))
    }

    /** @param fit уменьшить так, чтобы длинная сторона была не больше. Ноль — не уменьшать. */
    fun open(data: ByteArray, fit: Int = 0): Bitmap {
        val about = look(data) ?: throw PhotoUnreadableException()
        val shrink = sqrt(about.width.toDouble() * about.height / MOST_PIXELS)
        val longest = max(about.width, about.height)
        val side = if (fit > 0) min(fit, longest) else if (shrink > 1) (longest / shrink).toInt() else longest
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (longest / (inSampleSize * 2) >= side) inSampleSize *= 2
        }
        try {
            val source = BitmapFactory.decodeByteArray(data, 0, data.size, options) ?: throw PhotoUnreadableException()
            val scale = side.toFloat() / max(source.width, source.height)
            val matrix = Matrix().apply {
                // Стороны делаются целыми, иначе крайний ряд точек закрашен не до конца и выглядит тёмной линией.
                if (scale < 0.999f) postScale(sideOf(source.width, scale).toFloat() / source.width, sideOf(source.height, scale).toFloat() / source.height)
                postConcat(upright(about.orientation))
            }
            if (matrix.isIdentity) return source
            return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true).also { if (it !== source) source.recycle() }
        } catch (_: OutOfMemoryError) {
            throw PhotoUnreadableException()
        }
    }

    /** Прозрачное становится белым, как на бумаге. */
    fun toJpeg(picture: Bitmap, quality: Int): ByteArray {
        val solid = if (!picture.hasAlpha()) picture else Bitmap.createBitmap(picture.width, picture.height, Bitmap.Config.ARGB_8888).also {
            Canvas(it).apply { drawColor(Color.WHITE) }.drawBitmap(picture, 0f, 0f, null)
        }
        return ByteArrayOutputStream().also { solid.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
    }

    /** Середина картинки для кружка: JPEG не больше этой стороны. */
    fun square(data: ByteArray, side: Int): ByteArray {
        val whole = open(data, side * 3)
        val short = min(whole.width, whole.height)
        return toJpeg(shrink(Bitmap.createBitmap(whole, (whole.width - short) / 2, (whole.height - short) / 2, short, short), side), 86)
    }

    fun shrink(picture: Bitmap, side: Int): Bitmap {
        val scale = side.toFloat() / max(picture.width, picture.height)
        if (scale >= 1) return picture
        return Bitmap.createScaledBitmap(picture, sideOf(picture.width, scale), sideOf(picture.height, scale), true)
    }

    private fun sideOf(length: Int, scale: Float) = (length * scale).roundToInt().coerceAtLeast(1)

    /** Крошечная размытая копия. Растянутая, она закрывает место по бокам высокой картинки, а весит несколько килобайт. */
    fun blur(picture: Bitmap): Bitmap {
        val small = shrink(picture, 48).let { if (it.config == Bitmap.Config.ARGB_8888) it else it.copy(Bitmap.Config.ARGB_8888, false) }
        val (width, height) = small.width to small.height
        var pixels = IntArray(width * height).also { small.getPixels(it, 0, width, 0, 0, width, height) }
        repeat(3) { pixels = smear(smear(pixels, width, height, 1, width), height, width, width, 1) }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    /** Каждая точка становится средней из соседних в своём ряду. За краем повторяется крайняя. */
    private fun smear(from: IntArray, length: Int, lines: Int, step: Int, nextLine: Int): IntArray {
        val radius = 3
        val to = IntArray(from.size)
        for (line in 0 until lines) for (at in 0 until length) {
            var (red, green, blue) = Triple(0, 0, 0)
            for (near in -radius..radius) {
                val color = from[line * nextLine + (at + near).coerceIn(0, length - 1) * step]
                red += Color.red(color)
                green += Color.green(color)
                blue += Color.blue(color)
            }
            val count = radius * 2 + 1
            to[line * nextLine + at * step] = Color.rgb(red / count, green / count, blue / count)
        }
        return to
    }

    /** Как повернуть и отразить, чтобы верх оказался сверху. Номера такие же, как в EXIF. */
    private fun upright(orientation: Int) = Matrix().apply {
        when (orientation) {
            2 -> postScale(-1f, 1f)
            3 -> postRotate(180f)
            4 -> postScale(1f, -1f)
            5 -> { postRotate(90f); postScale(-1f, 1f) }
            6 -> postRotate(90f)
            7 -> { postRotate(-90f); postScale(-1f, 1f) }
            8 -> postRotate(-90f)
        }
    }

    private val time = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss")

    private fun takenAt(exif: ExifInterface): OffsetDateTime? = try {
        exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)?.let { text ->
            val moment = LocalDateTime.parse(text.trim(), time)
            val zone = exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)?.trim()?.let(ZoneOffset::of)
            // Если пояс не записан, считаем, что снимали там же, где находится телефон.
            if (moment.year < 1970) null else moment.atOffset(zone ?: ZoneId.systemDefault().rules.getOffset(moment))
        }
    } catch (_: DateTimeException) {
        null
    }
}
