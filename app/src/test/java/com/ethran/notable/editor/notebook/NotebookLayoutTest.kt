package com.ethran.notable.editor.notebook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.PageViewport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotebookLayoutTest {
    // 0..1000, 1000..1500, 1500..2500; the middle one narrower.
    private val layout = NotebookLayout(
        listOf("a" to SheetSize(800, 1000), "b" to SheetSize(600, 500), "c" to SheetSize(800, 1000)),
    )
    private val a = layout["a"]!!
    private val b = layout["b"]!!
    private val c = layout["c"]!!

    private fun ids(pages: List<PlacedPage>) = pages.joinToString("") { it.pageId }

    @Test
    fun `pages follow each other, centred on the widest`() {
        assertEquals(IntRect(0, 0, 800, 2500), layout.areaSeenFrom(a))
        assertEquals(listOf(0, 1000, 1500), layout.pages.map { it.top })
        assertEquals(listOf(0, 100, 0), layout.pages.map { it.left })
        assertEquals(IntRect(-100, -1000, 700, 1500), layout.areaSeenFrom(b))
        assertNull(layout["another"])
    }

    @Test
    fun `a height belongs to the page there, or to the nearest`() {
        val at = mapOf(
            -500.0 to "a", 0.0 to "a", 999.0 to "a", 1000.0 to "b", 1499.0 to "b", 1500.0 to "c",
            2500.0 to "c", 9000.0 to "c",
        )
        for ([y, page] in at) assertEquals("at $y", page, layout.pageAt(y).pageId)
    }

    @Test
    fun `only pages with some sheet in the range are in it`() {
        assertEquals("a", ids(layout.pagesBetween(-300.0, 1000.0)))
        assertEquals("ab", ids(layout.pagesBetween(999.0, 1001.0)))
        assertEquals("bc", ids(layout.pagesBetween(1000.0, 5000.0)))
        assertEquals("", ids(layout.pagesBetween(2500.0, 5000.0)))
        assertEquals("", ids(layout.pagesBetween(-300.0, 0.0)))
    }

    @Test
    fun `ink reaches the neighbours of its page and no further`() {
        val long = NotebookLayout(List(6) { "$it" to SheetSize(800, 1000) })
        val inPage3 = long.pages[3].top + 500.0
        assertEquals("234", ids(long.pagesWithContentBetween(inPage3, inPage3 + 10)))
        assertEquals("01", ids(long.pagesWithContentBetween(0.0, 10.0)))
    }

    @Test
    fun `another focus shows the same view`() {
        val view = StripViewport(layout, a, PageViewport(Offset(-50f, 700.5f), 1.5f), IntSize(1200, 900))
        fun StripViewport.focusedOn(page: PlacedPage) = StripViewport(layout, page, viewportOf(page), size)
        val onB = view.focusedOn(b)
        assertEquals(PageViewport(Offset(-150f, 700.5f - 1000f), 1.5f), onB.viewport)
        for (page in layout.pages) {
            assertEquals(view.viewportOf(page), onB.viewportOf(page))
            assertEquals(view.screenAreaOf(page), onB.screenAreaOf(page))
        }
        assertEquals(view.viewport, onB.focusedOn(a).viewport)
        assertEquals(IntRect(75, 0, 1200, 900), view.area)
        assertEquals(view.area, onB.area)
        assertEquals("ab", ids(view.pagesBetween()))
        assertEquals("b", view.pageAt(600f).pageId)
    }

    @Test
    fun `scrolled by whole pixels, every page moves by as many`() {
        val zoom = 1.37f
        var view = StripViewport(layout, a, PageViewport(Offset(-50.3f, 700.7f), zoom), IntSize(1200, 900))
        repeat(100) {
            val from = view.roundedToPixels()
            val next = StripViewport(layout, a, from.copy(scroll = from.scroll + Offset(3f, -7f) / zoom), IntSize(1200, 900))
            for (page in layout.pages) assertEquals(view.screenAreaOf(page).translate(-3, 7), next.screenAreaOf(page))
            view = next
        }
    }

    @Test
    fun `a page far down a long notebook sits to the pixel where the first one would`() {
        val long = NotebookLayout(List(20_000) { "$it" to SheetSize(1404, 1985) })
        val viewport = PageViewport(Offset(3.25f, 1000.75f), 2f)
        fun seen(index: Int) = StripViewport(long, long.pages[index], viewport, IntSize(1404, 1872)).run {
            pagesBetween().map { screenAreaOf(it) } to pageAt(1967f).index - index
        }
        assertEquals(seen(1), seen(19_000))
    }
}
