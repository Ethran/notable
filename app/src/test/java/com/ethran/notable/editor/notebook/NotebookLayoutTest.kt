package com.ethran.notable.editor.notebook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.PageViewport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotebookLayoutTest {
    private val gap = 40

    // 0..1000, 1040..1540, 1580..2580; the middle one narrower.
    private val layout = NotebookLayout(
        listOf("a" to SheetSize(800, 1000), "b" to SheetSize(600, 500), "c" to SheetSize(800, 1000)), gap,
    )
    private val a = layout["a"]!!
    private val b = layout["b"]!!
    private val c = layout["c"]!!

    private fun ids(pages: List<PlacedPage>) = pages.joinToString("") { it.pageId }

    @Test
    fun `pages follow each other, centred on the widest`() {
        assertEquals(IntRect(0, 0, 800, 2580), layout.areaFrom(a))
        assertEquals(listOf(0, 1040, 1580), layout.pages.map { it.top })
        assertEquals(listOf(0, 100, 0), layout.pages.map { it.left })
        assertEquals(IntRect(-100, -1040, 700, 1540), layout.areaFrom(b))
        assertNull(layout["another"])
    }

    @Test
    fun `a height belongs to the page there, or to the nearest`() {
        val at = mapOf(
            -500.0 to "a", 0.0 to "a", 999.0 to "a", 1019.0 to "a", 1021.0 to "b",
            1040.0 to "b", 1559.0 to "b", 1561.0 to "c", 2580.0 to "c", 9000.0 to "c",
        )
        for ((y, page) in at) assertEquals("at $y", page, layout.pageAt(y).pageId)
    }

    @Test
    fun `only pages with some sheet in the range are in it`() {
        assertEquals("a", ids(layout.pagesBetween(-300.0, 1040.0)))
        assertEquals("ab", ids(layout.pagesBetween(999.0, 1041.0)))
        assertEquals("", ids(layout.pagesBetween(1000.0, 1040.0)))
        assertEquals("bc", ids(layout.pagesBetween(1000.0, 5000.0)))
        assertEquals("", ids(layout.pagesBetween(2580.0, 5000.0)))
        assertEquals("", ids(layout.pagesBetween(-300.0, 0.0)))
    }

    @Test
    fun `written beside the pages too, ink reaches the neighbours of its page and no further`() {
        val long = NotebookLayout(List(6) { "$it" to SheetSize(800, 1000) }, gap)
        val inPage3 = long.pages[3].top + 500.0
        assertEquals("234", ids(long.pagesReaching(inPage3, inPage3 + 10)))
        assertEquals(long.pages[2].top..long.pages[4].bottom, long.inkSpan(long.pages[3], beside = true))
        assertEquals(0..long.pages[1].bottom, long.inkSpan(long.pages[0], beside = true))
    }

    @Test
    fun `kept to the pages, pen and ink stay off the gaps and the desk`() {
        // Page a's end, the gap, all of b, the gap, c's start; the strip stands out of the view on the left.
        val view = StripView(layout, a, PageViewport(Offset(50f, 900f), 1f), 1000, 800)
        assertEquals(listOf(IntRect(0, 0, 750, 100), IntRect(50, 140, 650, 640), IntRect(0, 680, 750, 800)), view.sheets)
        assertEquals(IntRect(-50, -900, 750, 100), view.inkArea(a, beside = false))
        assertEquals(IntRect(50, 140, 650, 640), view.inkArea(b, beside = false))
        // Put down over the edge, or on the next page, ink goes back onto its own.
        assertEquals(-60, layout.shiftIntoSpan(a, 900, 1060, beside = false))
        assertEquals(-200, layout.shiftIntoSpan(a, 1100, 1200, beside = false))
        assertEquals(30, layout.shiftIntoSpan(a, -30, 100, beside = false))
        assertEquals(0, layout.shiftIntoSpan(b, 1040, 1540, beside = false))
    }

    @Test
    fun `ink put down past the neighbours of its page moves back to where it shows`() {
        // 0..1000, 1040..2040, 2080..3080, …
        val long = NotebookLayout(List(6) { "$it" to SheetSize(800, 1000) }, gap)
        fun shift(page: Int, top: Int, bottom: Int) = long.shiftIntoSpan(long.pages[page], top, bottom, beside = true)
        assertEquals("on the neighbour", 0, shift(0, 1900, 2040))
        assertEquals("two pages down", 2040 - 2600, shift(0, 2500, 2600))
        assertEquals("partly over", -60, shift(0, 1900, 2100))
        assertEquals("two pages up", 2080 - 100, shift(3, 100, 200))
        assertEquals("longer than it shows", 0, shift(2, 900, 4200))
        assertEquals("on the desk past the last page", 0, shift(4, 6300, 6400))
        assertEquals("on the desk above the first", 0, shift(1, -300, -200))
    }

    @Test
    fun `another focus shows the same view`() {
        val view = StripView(layout, a, PageViewport(Offset(-50f, 700.5f), 1.5f), 1200, 900)
        val onB = view.focusedOn(b)
        assertEquals(PageViewport(Offset(-150f, 700.5f - 1040f), 1.5f), onB.viewport)
        for (page in layout.pages) {
            assertEquals(view.viewportOf(page), onB.viewportOf(page))
            assertEquals(view.onScreen(page), onB.onScreen(page))
        }
        assertEquals(view.viewport, onB.focusedOn(a).viewport)
        assertEquals(IntRect(75, 0, 1200, 900), view.area)
        assertEquals(view.area, onB.area)
        assertEquals("ab", ids(view.pagesBetween()))
        assertEquals("b", view.pageAt(600f).pageId)
    }

    @Test
    fun `every page on the screen is held before one next to it`() {
        val long = NotebookLayout(List(20) { "$it" to SheetSize(800, 1000) }, gap)
        for (y in listOf(0f, 300f, 600f)) {
            val view = StripView(long, long.pages[5], PageViewport(Offset(0f, y), .1f), 400, 760)
            assertEquals("$y down", long.pages.subList(5, 13), view.pagesToHold(8).sortedBy { it.index })
        }
    }

    @Test
    fun `scrolled by whole pixels, every page moves by as many`() {
        val zoom = 1.37f
        var view = StripView(layout, a, PageViewport(Offset(-50.3f, 700.7f), zoom), 1200, 900)
        repeat(100) {
            val from = view.onWholePixels()
            val next = StripView(layout, a, from.copy(scroll = from.scroll + Offset(3f, -7f) / zoom), 1200, 900)
            for (page in layout.pages) assertEquals(view.onScreen(page).translate(-3, 7), next.onScreen(page))
            view = next
        }
    }

    @Test
    fun `a page far down a long notebook sits to the pixel where the first one would`() {
        val long = NotebookLayout(List(20_000) { "$it" to SheetSize(1404, 1985) }, gap)
        val viewport = PageViewport(Offset(3.25f, 1000.75f), 2f)
        fun seen(index: Int) = StripView(long, long.pages[index], viewport, 1404, 1872).run {
            pagesBetween().map { onScreen(it) } to pageAt(1967f).index - index
        }
        assertEquals(seen(1), seen(19_000))
    }
}
