package com.mediasafe.app.papers

import com.mediasafe.app.storage.ErrorLog
import com.mediasafe.app.storage.OptionsStore
import com.mediasafe.app.telegram.Backgrounds
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException

/** Фон ленты: какой выбран, какие есть ещё и где их взять. */
class Wallpapers(private val options: OptionsStore, private val store: PaperStore, private val telegram: Backgrounds) {
    private val loading = Semaphore(3)
    private val _version = MutableStateFlow(0)

    /** Растёт, когда на телефоне появились новые фоны или исчезли старые. */
    val version: StateFlow<Int> = _version.asStateFlow()

    /** Классического узора на телефоне ещё нет. */
    val isEmpty: Boolean get() = store.offer.classic?.let(::saved) == null

    /** Читается ли файл с рисунком. Проверяется до того, как приложение ему доверится. */
    var canRead: suspend (PaperView) -> Boolean = { true }

    /**
     * Что показывать сейчас. Если пользователь ничего не выбирал, это классический узор Telegram. Пока его нет,
     * а также когда выбранный файл пропал, вместо него собственный фон приложения.
     */
    fun current(dark: Boolean): PaperView = options.state.value.run { if (dark) darkPaper else lightPaper }?.let(::saved) ?: usual(dark)

    /** Фон, который стоит, пока пользователь не выбрал другой. */
    fun usual(dark: Boolean): PaperView {
        val view = store.offer.classic?.let(::saved) ?: return PaperView(Paper.own(dark))
        // В тёмной теме те же рисунки, но на графите.
        return if (dark) view.copy(paper = Paper(view.paper.id, view.paper.kind, isDark = true, colors = Paper.GRAPHITE, angle = 315, ink = Ink.LIGHTER, intensity = 8)) else view
    }

    /** Галерея: сначала свой фон и картинки пользователя, потом обои Telegram. Подходящие к теме идут раньше. */
    fun gallery(dark: Boolean): List<Paper> = (listOf(Paper.own(dark), usual(dark).paper) + store.mine + store.offer.papers.sortedBy { it.isDark != dark }).distinct()

    /** Ставит фон для светлой или тёмной темы. Null возвращает обычный. */
    fun choose(paper: Paper?, dark: Boolean) = options.update { if (dark) it.copy(darkPaper = paper) else it.copy(lightPaper = paper) }

    /** Спрашивает у Telegram, какие есть обои, и приносит классический узор и выбранные, если их ещё нет на телефоне. */
    suspend fun refresh() {
        val offered = telegram.list()
        val classic = offered.firstOrNull { it.id == Backgrounds.CLASSIC && !it.isDark } ?: telegram.find(Backgrounds.CLASSIC) ?: offered.firstOrNull { it.kind == PaperKind.PATTERN && !it.isDark }
        store.remember(PaperOffer(classic, offered))
        _version.update { it + 1 }
        for (needed in listOfNotNull(classic, options.state.value.lightPaper, options.state.value.darkPaper)) if (!needed.mine) load(needed)
    }

    /** Фон с рисунком в полном качестве: с телефона или из Telegram. Null, если получить его не удалось. */
    suspend fun load(paper: Paper): PaperView? = saved(paper) ?: fetch(paper, small = false)?.let { PaperView(paper, it) }

    /** То, чего хватит для маленькой плитки. Без рисунка видна хотя бы заливка. */
    suspend fun sample(paper: Paper): PaperView = PaperView(paper, if (!paper.needsFile) null else store.fileOf(paper, small = true) ?: store.fileOf(paper) ?: fetch(paper, small = true))

    /** Своя картинка, уже готовая: JPEG. */
    fun add(picture: ByteArray): Paper = store.add(picture).also { _version.update { it + 1 } }

    /** Убирает копию картинки пользователя. Исходный файл остаётся на месте. */
    fun remove(paper: Paper) {
        store.drop(paper)
        fun without(chosen: Paper?) = chosen?.takeIf { !it.mine || it.id != paper.id }
        options.update { it.copy(lightPaper = without(it.lightPaper), darkPaper = without(it.darkPaper)) }
        _version.update { it + 1 }
    }

    private fun saved(paper: Paper): PaperView? = if (!paper.needsFile) PaperView(paper) else store.fileOf(paper)?.let { PaperView(paper, it) }

    private suspend fun fetch(paper: Paper, small: Boolean): PaperFile? = loading.withPermit {
        store.fileOf(paper, small)?.let { return it }
        val content = (if (paper.mine) null else telegram.download(paper, small)) ?: return null
        val file = store.keep(paper, content, small)
        // Маленькая картинка всегда простая, а в рисунке может оказаться то, чего приложение не понимает.
        if (!small && !canRead(PaperView(paper, file))) {
            ErrorLog.write("Обои", IOException("Рисунок «${paper.id}» не читается"))
            store.drop(paper)
            return null
        }
        if (!small) _version.update { it + 1 }
        file
    }
}
