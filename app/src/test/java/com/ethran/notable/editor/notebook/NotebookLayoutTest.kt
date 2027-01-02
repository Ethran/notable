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

    /** The whole strip at zoom 1, from the top. */
    private fun viewOf(layout: NotebookLayout) =
        StripViewport(layout, layout.pages.first(), PageViewport(), IntSize(layout.width, layout.height))

    @Test
    fun `a height belongs to the page there, or to the nearest`() {
        val at = mapOf(
            -500f to "a", 0f to "a", 999f to "a", 1000f to "b", 1499f to "b", 1500f to "c", 2500f to "c", 9000f to "c",
        )
        for ([y, page] in at) assertEquals("at $y", page, viewOf(layout).pageAt(y).pageId)
    }

    @Test
    fun `only pages with some sheet in the range are in it`() {
        val view = viewOf(layout)
        assertEquals("a", ids(view.visiblePages(-300, 1000)))
        assertEquals("ab", ids(view.visiblePages(999, 1001)))
        assertEquals("bc", ids(view.visiblePages(1000, 5000)))
        assertEquals("", ids(view.visiblePages(2500, 5000)))
        assertEquals("", ids(view.visiblePages(-300, 0)))
    }

    @Test
    fun `ink reaches the neighbours of its page and no further`() {
        val view = viewOf(NotebookLayout(List(6) { "$it" to SheetSize(800, 1000) }))
        assertEquals("234", ids(view.pagesToDraw(3500, 3510)))
        assertEquals("up to a break", "01", ids(view.pagesToDraw(0, 1000)))
        assertEquals("from a break", "0123", ids(view.pagesToDraw(1000, 2001)))
    }

    @Test
    fun `a page shows with its sheet and the ink that runs over onto its neighbours`() {
        val view = StripViewport(layout, c, PageViewport(Offset(0f, -100f)), IntSize(800, 600)) // c begins at 100
        assertEquals("its sheet", IntRect(0, 100, 800, 600), view.visibleAreaOf(c, ink = null))
        assertNull("out of view", view.visibleAreaOf(a, ink = IntRect(100, -500, 200, -450)))
        assertEquals("over b", IntRect(100, 0, 200, 50), view.visibleAreaOf(a, ink = IntRect(100, -500, 200, 50)))
        assertEquals("not over c too", IntRect(100, 0, 200, 100), view.visibleAreaOf(a, ink = IntRect(100, -500, 200, 300)))
    }

    @Test
    fun `each pixel belongs to the page drawn there, at any zoom and far down`() {
        val long = NotebookLayout(List(20_000) { "$it" to SheetSize(1404, 1985) })
        for (zoom in listOf(0.3f, 0.77f, 1f, 1.25f, 1.37f, 3f)) for (index in listOf(0, 1, 19_000)) {
            val view = StripViewport(long, long.pages[index], PageViewport(Offset(0f, 1000f), zoom), IntSize(1404, 1872))
            val next = long.pages[index + 1]
            val start = view.screenAreaOf(next).top
            val at = "page $index at zoom $zoom"
            assertEquals(at, index, view.pageAt(start - 1f).index)
            assertEquals(at, index + 1, view.pageAt(start.toFloat()).index)
            assertEquals(at, listOf(index), view.visiblePages(start - 1, start).map { it.index })
            assertEquals(at, listOf(index + 1), view.visiblePages(start, start + 1).map { it.index })
        }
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
        assertEquals(view.origin, onB.origin)
        assertEquals("ab", ids(view.visiblePages()))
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
    fun `zoomed far out, the page in focus and those around the middle are loaded`() {
        val long = NotebookLayout(List(30) { "$it" to SheetSize(1000, 100) })
        val view = StripViewport(long, long.pages[0], PageViewport(Offset.Zero, 1f), IntSize(1000, 3000))
        val loaded = view.pagesToLoad(6).map { it.index }
        assertEquals(0, loaded.first())
        assertEquals(setOf(13, 14, 15, 16, 17), loaded.drop(1).toSet())
    }

    @Test
    fun `a page far down a long notebook sits to the pixel where the first one would`() {
        val long = NotebookLayout(List(20_000) { "$it" to SheetSize(1404, 1985) })
        val viewport = PageViewport(Offset(3.25f, 1000.75f), 2f)
        fun seen(index: Int) = StripViewport(long, long.pages[index], viewport, IntSize(1404, 1872)).run {
            visiblePages().map { screenAreaOf(it) } to pageAt(1967f).index - index
        }
        assertEquals(seen(1), seen(19_000))
    }
}
