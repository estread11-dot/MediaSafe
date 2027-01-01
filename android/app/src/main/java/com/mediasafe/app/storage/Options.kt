package com.mediasafe.app.storage

import com.mediasafe.app.papers.Paper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

enum class Theme { LIGHT, DARK, SYSTEM }

/** Порядок в сведениях: в самой ленте он всегда один, как добавляли. */
enum class SortBy { DATE, NAME, SIZE }

/** Раздел: всё подряд или материалы одного вида. Те же, что на синей полосе у программы для компьютера. */
enum class Section { ALL, PHOTOS, VIDEOS, MUSIC, FILES, NOTES }

/** Видео в ленте. */
enum class FeedVideo {
    /** Играют сами, но по мобильной сети ничего не скачивают. */
    WIFI,

    /** Играют сами через любую сеть. */
    ALWAYS,

    /** Видна только картинка. Само видео скачивается, когда по нему нажмут. */
    PICTURE,
}

/** Что делать, когда запись доиграла. */
enum class Repeat {
    OFF,

    /** Играть эту же запись по кругу. */
    ONE,

    /** Включать следующую, а после последней первую. */
    ALL,
}

/** Настройки, в которых нет ничего секретного. Группы, названия и ключи сюда не попадают. */
@Serializable
data class Options(
    val theme: Theme = Theme.LIGHT,

    /** Сколько места разрешено занимать под копии из Telegram. */
    val cacheLimit: Long = 1L shl 30,

    /** Через сколько минут после ухода из приложения запирать архив. Ноль — сразу. */
    val lockAfterMinutes: Int = 1,

    val sort: SortBy = SortBy.DATE,
    val sortBackwards: Boolean = false,

    /** Собирать снимки, добавленные вместе, в альбомы. Иначе у каждого своё сообщение. */
    val groupPictures: Boolean = false,

    /** Размер букв в сообщениях. */
    val textSize: Int = USUAL_TEXT,

    /** Разделы, которые убрали с вкладок. */
    val hiddenSections: Set<Section> = emptySet(),

    val feedVideo: FeedVideo = FeedVideo.WIFI,
    val videoRepeat: Repeat = Repeat.OFF,

    /** Горизонтальное видео на стоящем экране показывать лёжа, чтобы оно заняло его целиком. */
    val turnVideos: Boolean = true,
    val musicRepeat: Repeat = Repeat.OFF,

    /** Фон ленты в светлой и тёмной теме. Null — обычный. */
    val lightPaper: Paper? = null,
    val darkPaper: Paper? = null,

    /** Запрещать снимки экрана. */
    val hideOnShots: Boolean = true,

    /** Вместо картинок видео стоят заглушки: посторонний не увидит, что в них. */
    val hideVideos: Boolean = false,

    /** Следующее видео скачивается заранее, пока смотрят это. По мобильной сети — только с отдельного разрешения. */
    val nextAhead: Boolean = true,
    val nextAheadMobile: Boolean = false,

    /** О том, что открытые видео лежат без шифрования, уже сказано. */
    val trustExplained: Boolean = false,

    /** Самому узнавать, нет ли новой версии. Ставится она только по нажатию. */
    val checkUpdates: Boolean = true,

    /** Пользователь подтвердил, что сохранил ключ восстановления в надёжном месте. */
    val keySaved: Boolean = false,

    /** Пользователь отказался от страховки, и предлагать её больше не надо. */
    val noInsurance: Boolean = false,

    /** Случайный номер категории, в которую снимали в прошлый раз. Её название есть только в зашифрованном каталоге. */
    val lastCategory: String = "",

    /** Архив целиком сверяли с группой в последний раз, секунды с 1970 года. */
    val checkedAt: Long = 0,
) {
    companion object {
        const val USUAL_TEXT = 16
        const val SMALLEST_TEXT = 12
        const val LARGEST_TEXT = 28
    }
}

class OptionsStore(private val file: File) {
    private val _state = MutableStateFlow(load())
    val state: StateFlow<Options> = _state.asStateFlow()

    @Synchronized
    fun update(change: (Options) -> Options) {
        val next = change(_state.value)
        if (next == _state.value) return
        _state.value = next
        try {
            SafeFile.write(file, Json.encodeToString(next).toByteArray())
        } catch (e: IOException) {
            ErrorLog.write("Настройки", e)
        }
    }

    private fun load(): Options = SafeFile.read(file)?.let {
        try {
            Lenient.decodeFromString<Options>(String(it))
        } catch (_: IllegalArgumentException) {
            null
        }
    } ?: Options()

    private companion object {
        val Lenient = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    }
}
