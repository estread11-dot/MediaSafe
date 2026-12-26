package com.mediasafe.app

import com.mediasafe.app.fake.FakePaper
import com.mediasafe.app.papers.Ink
import com.mediasafe.app.papers.Paper
import com.mediasafe.app.papers.PaperKind
import com.mediasafe.app.papers.Tgv
import com.mediasafe.app.telegram.Backgrounds
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Фон ленты: обои приходят из Telegram, а своя картинка лежит на телефоне зашифрованной. */
class PaperTest : Lab() {
    private val classic = FakePaper(Backgrounds.CLASSIC, "узор".toByteArray(), "маленький узор".toByteArray(), isPattern = true, colors = listOf(0xDBDDBB, 0x6BA587, 0xD5D88D, 0x88B884))
    private val night = FakePaper("ночь", "снимок".toByteArray(), "маленький снимок".toByteArray(), dark = true, blurred = true)
    private val plain = FakePaper("a8e0d0-f6efb8", colors = listOf(0xA8E0D0, 0xF6EFB8), angle = 45)

    @Test
    fun `сначала стоит классический узор Telegram`() = runBlocking {
        val (device, _) = newArchive()
        val papers = device.engine.papers
        // Пока Telegram ничего не прислал, лента не пустая: у приложения есть свой рисунок.
        assertEquals(PaperKind.OWN, papers.current(false).paper.kind)
        cloud.papers = listOf(classic, night, plain)
        papers.refresh()
        val view = papers.current(false)
        assertEquals(Triple(PaperKind.PATTERN, "dbddbb~6ba587~d5d88d~88b884", Ink.DARKER), Triple(view.paper.kind, view.paper.colors, view.paper.ink))
        assertArrayEquals("узор".toByteArray(), view.file!!.read())
        // В тёмной теме тот же рисунок лежит на графите.
        assertEquals(Triple(Paper.GRAPHITE, Ink.LIGHTER, view.file), papers.current(true).let { Triple(it.paper.colors, it.paper.ink, it.file) })
        assertEquals(listOf("own", Backgrounds.CLASSIC, "a8e0d0-f6efb8", "ночь"), papers.gallery(false).map { it.id })
        assertEquals(listOf("own", Backgrounds.CLASSIC, "ночь"), papers.gallery(true).map { it.id }.take(3))
        assertArrayEquals("маленький снимок".toByteArray(), papers.sample(papers.gallery(true)[2]).file!!.read())
    }

    @Test
    fun `слитная запись дуг разбирается`() {
        assertEquals("M0 -18 A18 18 0 1 1 -.1 -18 Zm8 -26 a4 5 0 1 1 .1 0 4 5 0 0 1 2e-3 -4.5 .5 z", Tgv.spaced("M0-18A18 18 0 11-.1-18Zm8,-26a4 5 0 11.1 0 4 5 0 012e-3-4.5.5z"))
    }

    @Test
    fun `выбранный фон помнится и виден без связи`() = runBlocking {
        cloud.papers = listOf(classic, night, plain)
        val (device, _) = newArchive()
        until("узор пришёл") { !device.engine.papers.isEmpty }
        val chosen = device.engine.papers.gallery(true).first { it.id == "ночь" }
        assertTrue(chosen.blur)
        device.engine.papers.load(chosen)
        device.engine.papers.choose(chosen.copy(blur = false), dark = true)
        device.crash()
        cloud.online = false
        device.start(ready = false)
        val view = device.engine.papers.current(true)
        assertEquals("ночь" to false, view.paper.id to view.paper.blur)
        assertArrayEquals("снимок".toByteArray(), view.file!!.read())
        assertEquals(Backgrounds.CLASSIC, device.engine.papers.current(false).paper.id)
        // Рисунок стёрли: вместо него обычный фон.
        view.file!!.file.delete()
        assertEquals(Backgrounds.CLASSIC, device.engine.papers.current(true).paper.id)
        cloud.online = true
    }

    @Test
    fun `своя картинка не лежит открыто, а непонятный рисунок не остаётся`() = runBlocking {
        cloud.papers = listOf(classic, night)
        val (device, _) = newArchive()
        val papers = device.engine.papers
        until("узор пришёл") { !papers.isEmpty }
        val mine = papers.add(content("отпуск.jpg", 5000))
        papers.choose(mine, dark = false)
        assertArrayEquals(content("отпуск.jpg", 5000), papers.current(false).file!!.read())
        assertFalse(File(device.folder, "papers").walk().filter { it.isFile }.any { String(content("отпуск.jpg", 60)) in String(it.readBytes()) })
        papers.remove(mine)
        assertEquals(Backgrounds.CLASSIC, papers.current(false).paper.id)
        assertFalse(mine in papers.gallery(false))
        papers.canRead = { false }
        assertNull(papers.load(papers.gallery(true).first { it.id == "ночь" }))
    }
}
