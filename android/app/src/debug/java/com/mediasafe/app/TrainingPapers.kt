package com.mediasafe.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import com.mediasafe.app.fake.FakePaper
import com.mediasafe.app.papers.Tgv
import com.mediasafe.app.telegram.Backgrounds
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.zip.GZIPOutputStream
import kotlin.math.sin
import kotlin.random.Random

/**
 * Обои для учебного режима. Настоящие обои Telegram сюда класть нельзя, поэтому все узоры и картинки нарисованы
 * здесь же, кодом. Устроены они так же, как настоящие.
 */
object TrainingPapers {
    private const val WIDTH = 1440
    private const val HEIGHT = 2960
    private val animals = listOf(
        "M-26-8L-22-30-8-20H8L22-30 26-8C28 14 14 26 0 26S-28 14-26-8ZM-11-2h.1M11-2h.1M-4 8l4 4 4-4M-34 4l-12-3M-34 10l-12 2M34 4l12-3M34 10l12 2",
        "M-30 0C-16-18 10-18 24 0 10 18-16 18-30 0ZM24 0L40-12V12ZM-16-3h.1M-4-10C2-4 2 4-4 10",
        "M-28 6C-20-14 4-18 16-6L28-8 18 4C14 20-10 24-28 6ZM10-4h.1M-12 4C-4 12 6 10 8 2",
        "M-20-6C-32-20-42-6-30 0-42 6-32 20-20 6H20C32 20 42 6 30 0 42-6 32-20 20-6Z",
        "M-10 6c6-7 14-7 20 0 5 6 1 13-5 12-4-1-6-1-10 0-6 1-10-6-5-12zM-14-4a4 5 0 11.1 0zM-5-12a4 5 0 11.1 0zM6-12a4 5 0 11.1 0zM15-4a4 5 0 11.1 0z",
    )
    private val sky = listOf(
        "M0-18A18 18 0 11-.1-18ZM-16 8C-40 22-34 28-4 14 28-2 46-20 16-8", "M8-26A26 26 0 1024 14 20 20 0 018-26Z",
        "M0-24L7-8 24-7 11 4 15 21 0 12-15 21-11 4-24-7-7-8Z", "M-22 14a12 12 0 012-24 17 17 0 0133 4 10 10 0 01.6 20z",
    )

    val all by lazy {
        listOf(
            pattern(Backgrounds.CLASSIC, animals, listOf(0xDBDDBB, 0x6BA587, 0xD5D88D, 0x88B884)),
            pattern("space", sky, listOf(0xA5DCEF, 0x7FC4E6, 0xC9ECF4, 0x8FD3E3)),
            pattern("roses", animals, listOf(0xF9D5CB, 0xF2B3AA)),
            FakePaper("a8e0d0-f6efb8?rotation=45", colors = listOf(0xA8E0D0, 0xF6EFB8), angle = 45),
            FakePaper("hills", landscape(1080, 1920, false), landscape(180, 320, false)),
            FakePaper("mist", landscape(1080, 1920, false), landscape(180, 320, false), blurred = true),
            pattern("lights", animals, listOf(0x7FD6C2, 0xE8C37A, 0xF0917A, 0x6FB6E0), dark = true, inverted = true),
            FakePaper("night", landscape(1080, 1920, true), landscape(180, 320, true), dark = true),
            FakePaper("202427", colors = listOf(0x202427), dark = true),
        )
    }

    private fun pattern(name: String, figures: List<String>, colors: List<Int>, dark: Boolean = false, inverted: Boolean = false): FakePaper {
        val random = Random(name.length)
        val svg = StringBuilder("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 $WIDTH $HEIGHT\"><style>.a{fill:none;stroke:#000;stroke-width:3.4;stroke-linecap:round;stroke-linejoin:round}</style><g class=\"a\">")
        for (row in 0 until 16) for (column in 0 until 8) {
            val x = (column + 0.5) * WIDTH / 8 + random.nextInt(-14, 14)
            val y = (row + 0.5 + if (column % 2 == 0) 0.18 else -0.18) * HEIGHT / 16 + random.nextInt(-12, 12)
            svg.append("<g transform=\"translate(%.1f %.1f)rotate(%d)scale(%.2f)\"><path d=\"%s\"/></g><circle cx=\"%.1f\" cy=\"%.1f\" r=\"%d\"/>".format(Locale.ROOT, x, y, random.nextInt(-28, 28), 1.45 + random.nextDouble() * 0.35, figures[(row * 3 + column * 2 + random.nextInt(2)) % figures.size], x + 92, y + 70, random.nextInt(3, 9)))
        }
        val content = ByteArrayOutputStream().also { packed -> GZIPOutputStream(packed).use { it.write(svg.append("</g></svg>").toString().toByteArray()) } }.toByteArray()
        val small = draw(155, 320, Bitmap.CompressFormat.PNG) { stage -> Tgv.read(content)?.let { stage.scale(155 / it.width, 320 / it.height); stage.drawPicture(it.drawing) } }
        return FakePaper(name, content, small, isPattern = true, dark = dark, inverted = inverted, colors = colors, angle = 45)
    }

    /** Холмы и солнце или луна. */
    private fun landscape(width: Int, height: Int, night: Boolean) = draw(width, height, Bitmap.CompressFormat.JPEG) { stage ->
        stage.scale(width / 1080f, height / 1920f)
        fun shade(text: String) = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(text) }
        val (top, bottom) = if (night) "#1C2A2E" to "#4B6A68" else "#A9DCF0" to "#FCE9C6"
        stage.drawRect(0f, 0f, 1080f, 1920f, Paint().apply { shader = LinearGradient(0f, 0f, 0f, 1920f, Color.parseColor(top), Color.parseColor(bottom), Shader.TileMode.CLAMP) })
        stage.drawCircle(760f, 620f, 92f, shade(if (night) "#E9EDD6" else "#FFF6D8"))
        (if (night) listOf("#3E5A57", "#2F4846", "#223634", "#172523") else listOf("#A9D3BE", "#84BE9C", "#5FA47E", "#3F8463")).forEachIndexed { layer, color ->
            stage.drawPath(Path().apply {
                moveTo(0f, 1920f)
                for (x in 0..1080 step 12) lineTo(x.toFloat(), 960 + layer * 190 + 70 * sin(x / (170f + layer * 40) + layer * 1.7f) + 30 * sin(x / 71f + layer))
                lineTo(1080f, 1920f)
                close()
            }, shade(color))
        }
    }

    private fun draw(width: Int, height: Int, format: Bitmap.CompressFormat, work: (Canvas) -> Unit): ByteArray {
        val sheet = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        work(Canvas(sheet))
        return ByteArrayOutputStream().also { sheet.compress(format, 90, it) }.toByteArray()
    }
}
