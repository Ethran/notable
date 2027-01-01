package com.ethran.notable.editor.notebook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.toStrokePoints
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.utils.Pen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Date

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
        assertEquals(IntRect(0, 0, 800, 2500), layout.areaFrom(a))
        assertEquals(listOf(0, 1000, 1500), layout.pages.map { it.top })
        assertEquals(listOf(0, 100, 0), layout.pages.map { it.left })
        assertEquals(IntRect(-100, -1000, 700, 1500), layout.areaFrom(b))
        assertNull(layout["another"])
    }

    @Test
    fun `a height belongs to the page there, or to the nearest`() {
        val at = mapOf(
            -500.0 to "a", 0.0 to "a", 999.0 to "a", 1000.0 to "b", 1499.0 to "b", 1500.0 to "c",
            2500.0 to "c", 9000.0 to "c",
        )
        for ((y, page) in at) assertEquals("at $y", page, layout.pageAt(y).pageId)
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
        assertEquals(long.pages[2].top..long.pages[4].bottom, long.contentSpan(long.pages[3]))
        assertEquals(0..long.pages[1].bottom, long.contentSpan(long.pages[0]))
    }

    private fun stroke(page: String, left: Float, top: Float, bottom: Float) = Stroke(
        id = "$page $top", size = 1f, pen = Pen.BALLPEN, top = top, bottom = bottom, left = left, right = left + 10,
        points = listOf(StrokePoint(left, top), StrokePoint(left + 10, bottom)).toStrokePoints(), pageId = page,
        createdAt = Date(0), updatedAt = Date(0),
    )

    @Test
    fun `ink belongs to the page at the middle of its height, whole and where it was`() {
        val image = Image(id = "i", x = 300, y = -200, width = 50, height = 100, pageId = "c")
        val content = PageContent(
            listOf(stroke("a", 300f, 850f, 1050f), stroke("a", 300f, 910f, 1110f), stroke("a", 300f, 2500f, 9000f)),
            listOf(image),
        )
        val placed = layout.assignToPages(content)
        assertEquals("over the break, the middle still on its page", content.strokes[0], placed.strokes[0])
        assertEquals("the middle on the next page", stroke("b", 200f, -90f, 110f).copy(id = "a 910.0"), placed.strokes[1])
        assertEquals("far past the last page", "c", placed.strokes[2].pageId)
        assertEquals(image.copy(x = 200, y = 300, pageId = "b"), placed.images[0])
        assertEquals("back in one page's coordinates", content.strokes, layout.inCoordinatesOf(a, placed).strokes)
        val elsewhere = PageContent(listOf(stroke("deleted", 0f, 0f, 9f)))
        assertEquals("of a page the strip doesn't have", elsewhere, layout.assignToPages(elsewhere))
    }

    @Test
    fun `ink over a break shows whole`() {
        // Page a's end, all of b, c's start; the strip stands out of the view on the left.
        val view = StripViewport(layout, a, PageViewport(Offset(50f, 900f), 1f), 1000, 800)
        assertEquals(IntRect(0, -900, 1000, 600), view.contentArea(a))
        assertEquals(IntRect(0, -900, 1000, 1600), view.contentArea(b))
        assertEquals("drawn on its sheet", IntRect(50, 100, 650, 600), view.visibleAreaOf(b, content = IntRect.Zero))
        assertEquals("and over the next", IntRect(50, 100, 650, 720), view.visibleAreaOf(b, content = IntRect(100, 600, 200, 720)))
    }

    @Test
    fun `to ink off the screen it is up or down, and sideways only if that lies beside`() {
        val view = StripViewport(layout, a, PageViewport(Offset.Zero, 1f), 1000, 800)
        assertEquals(Offset(0f, 950f), view.scrollNeededFor(IntRect(700, 1300, 800, 1400)))
        assertEquals(Offset(650f, 0f), view.scrollNeededFor(IntRect(1100, 300, 1200, 500)))
    }

    @Test
    fun `a tool looks on the pages whose ink shows where it is used`() {
        // Pages a, b and c from 0, 100 and 150 of the screen down.
        val view = StripViewport(layout, a, PageViewport(Offset.Zero, .1f), 80, 400)
        fun under(area: IntRect) = ShownPages(view).pagesUnder(area).joinToString("") { it.pageId }
        assertEquals("ab", under(IntRect(20, 40, 60, 60)))
        assertEquals("abc", under(IntRect(20, 90, 60, 170)))
        assertEquals("a", ShownPages("a", view.viewport).pagesUnder(IntRect(20, 90, 60, 170)).single().pageId)
    }

    @Test
    fun `another focus shows the same view`() {
        val view = StripViewport(layout, a, PageViewport(Offset(-50f, 700.5f), 1.5f), 1200, 900)
        fun StripViewport.focusedOn(page: PlacedPage) = StripViewport(layout, page, viewportOf(page), width, height)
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
    fun `once four pages fit it is an overview, wherever it is scrolled`() {
        val long = NotebookLayout(List(20) { "$it" to SheetSize(800, 1000) })
        // Three pages are as high as this view at zoom 0.33, and four at 0.25.
        fun view(y: Float, zoom: Float) = StripViewport(long, long.pages[5], PageViewport(Offset(0f, y), zoom), 800, 1000)
        for (y in listOf(0f, 300f, 900f)) assertEquals(listOf(false, true), listOf(.33f, .25f).map { view(y, it).isOverview })
        assertEquals("a preview as wide as the page shows", 400, view(0f, .5f).previewWidth(long.pages[5]))
        assertEquals("or as in the largest overview", 229, view(0f, .05f).previewWidth(long.pages[5]))
    }

    @Test
    fun `slides are an overview once they are half as wide as the view, but a few among pages change nothing`() {
        fun isOverview(slides: Int, zoom: Float): Boolean {
            val layout = NotebookLayout(List(20) { "$it" to SheetSize(800, if (it < slides) 400 else 1000) })
            return StripViewport(layout, layout.pages[0], PageViewport(Offset.Zero, zoom), 800, 1000).isOverview
        }
        // Five slides fit at zoom 0.5.
        assertEquals(listOf(false, true), listOf(.51f, .49f).map { isOverview(slides = 20, it) })
        assertEquals(listOf(false, true), listOf(.33f, .25f).map { isOverview(slides = 5, it) })
    }

    @Test
    fun `scrolled by whole pixels, every page moves by as many`() {
        val zoom = 1.37f
        var view = StripViewport(layout, a, PageViewport(Offset(-50.3f, 700.7f), zoom), 1200, 900)
        repeat(100) {
            val from = view.roundedToPixels()
            val next = StripViewport(layout, a, from.copy(scroll = from.scroll + Offset(3f, -7f) / zoom), 1200, 900)
            for (page in layout.pages) assertEquals(view.screenAreaOf(page).translate(-3, 7), next.screenAreaOf(page))
            view = next
        }
    }

    @Test
    fun `a page far down a long notebook sits to the pixel where the first one would`() {
        val long = NotebookLayout(List(20_000) { "$it" to SheetSize(1404, 1985) })
        val viewport = PageViewport(Offset(3.25f, 1000.75f), 2f)
        fun seen(index: Int) = StripViewport(long, long.pages[index], viewport, 1404, 1872).run {
            pagesBetween().map { screenAreaOf(it) } to pageAt(1967f).index - index
        }
        assertEquals(seen(1), seen(19_000))
    }
}
