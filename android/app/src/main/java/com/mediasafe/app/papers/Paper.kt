package com.mediasafe.app.papers

import com.mediasafe.app.storage.DeviceCipher
import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.storage.VaultSilentException
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException

enum class PaperKind {
    /** Собственный узор приложения. */
    OWN,

    /** Узор Telegram поверх заливки. */
    PATTERN,

    /** Картинка: из Telegram или с телефона. */
    IMAGE,

    /** Только заливка. */
    FILL,
}

/** Как линии узора ложатся на заливку. */
enum class Ink {
    /** Темнее заливки. Так рисуются светлые обои Telegram. */
    DARKER,

    /** Светлее заливки. */
    LIGHTER,

    /** Фон чёрный, а заливка видна только в самих линиях. Так устроены многие тёмные обои Telegram. */
    GLOW,
}

/** Фон ленты: всё, что нужно, чтобы его нарисовать, кроме самого рисунка. Рисунок лежит рядом, в файле. */
@Serializable
data class Paper(
    /** Имя обоев в Telegram, а у своей картинки имя её копии. */
    val id: String,
    val kind: PaperKind = PaperKind.OWN,

    /** Картинку принёс сам пользователь. */
    val mine: Boolean = false,

    /** Подходит к тёмной теме. */
    val isDark: Boolean = false,

    /**
     * От одного до четырёх цветов в той же записи, что и в ссылках Telegram: «dbddbb~6ba587~d5d88d~88b884».
     * Один цвет — ровный фон, два — переход, три и четыре — свободный перелив.
     */
    val colors: String = "",

    /** Поворот перехода из двух цветов по часовой стрелке. Ноль — сверху вниз. */
    val angle: Int = 0,
    val ink: Ink = Ink.DARKER,

    /** Насыщенность узора, от 0 до 100. */
    val intensity: Int = 50,

    /** Картинку надо размыть. */
    val blur: Boolean = false,
) {
    val needsFile get() = kind == PaperKind.PATTERN || kind == PaperKind.IMAGE
    val palette: List<Int> get() = colors.split('~').mapNotNull { it.toIntOrNull(16)?.and(0xFFFFFF) }

    /** Тот же фон, даже если пользователь подкрутил насыщенность или размытие. */
    fun isLike(other: Paper) = copy(intensity = other.intensity, blur = other.blur) == other

    companion object {
        /** Небо и рисунки по теме приложения. */
        fun own(dark: Boolean) = Paper("own", isDark = dark)

        /** Графит, на который в тёмной теме ложится обычный узор. */
        const val GRAPHITE = "15181a~1a1e20~202427"
        fun colorsOf(colors: List<Int>) = colors.joinToString("~") { "%06x".format(it and 0xFFFFFF) }
    }
}

/** Файл с рисунком. Картинка, которую принёс пользователь, лежит зашифрованной: это может быть его снимок. */
data class PaperFile(val file: File, val cipher: DeviceCipher? = null) {
    /** Null, если прочитать не вышло. */
    fun read(): ByteArray? = try {
        file.readBytes().let { data -> if (cipher == null) data else cipher.unprotect(data) }
    } catch (e: IOException) {
        ErrorLog.write("Фон", e)
        null
    } catch (e: VaultSilentException) {
        ErrorLog.write("Фон", e)
        null
    }
}

/** Фон и файл с его рисунком. Файла может ещё не быть, тогда видна только заливка. */
data class PaperView(val paper: Paper, val file: PaperFile? = null)
