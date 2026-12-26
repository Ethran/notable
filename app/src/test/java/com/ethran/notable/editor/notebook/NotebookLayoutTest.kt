package com.ethran.notable.editor.notebook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import com.ethran.notable.data.Ink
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
    fun `ink reaches the neighbours of its page and no further`() {
        val long = NotebookLayout(List(6) { "$it" to SheetSize(800, 1000) }, gap)
        val inPage3 = long.pages[3].top + 500.0
        assertEquals("234", ids(long.pagesReaching(inPage3, inPage3 + 10)))
        assertEquals(long.pages[2].top..long.pages[4].bottom, long.inkSpan(long.pages[3]))
        assertEquals(0..long.pages[1].bottom, long.inkSpan(long.pages[0]))
    }

    private fun stroke(page: String, left: Float, top: Float, bottom: Float) = Stroke(
        id = "$page $top", size = 1f, pen = Pen.BALLPEN, top = top, bottom = bottom, left = left, right = left + 10,
        points = listOf(StrokePoint(left, top), StrokePoint(left + 10, bottom)).toStrokePoints(), pageId = page,
        createdAt = Date(0), updatedAt = Date(0),
    )

    @Test
    fun `ink belongs to the page at the middle of its height, whole and where it was`() {
        val image = Image(id = "i", x = 300, y = -200, width = 50, height = 100, pageId = "c")
        val ink = Ink(
            listOf(stroke("a", 300f, 900f, 1100f), stroke("a", 300f, 950f, 1150f), stroke("a", 300f, 2500f, 9000f)),
            listOf(image),
        )
        val placed = layout.placed(ink)
        assertEquals("over the break, the middle still on its page", ink.strokes[0], placed.strokes[0])
        assertEquals("the middle on the next page", stroke("b", 200f, -90f, 110f).copy(id = "a 950.0"), placed.strokes[1])
        assertEquals("far past the last page", "c", placed.strokes[2].pageId)
        assertEquals(image.copy(x = 200, y = 340, pageId = "b"), placed.images[0])
        assertEquals("back in one page's coordinates", ink.strokes, layout.onto(a, placed).strokes)
        val elsewhere = Ink(listOf(stroke("deleted", 0f, 0f, 9f)))
        assertEquals("of a page the strip doesn't have", elsewhere, layout.placed(elsewhere))
    }

    @Test
    fun `kept to the pages, the pen stays off the gaps, but ink over a break shows whole`() {
        // Page a's end, the gap, all of b, the gap, c's start; the strip stands out of the view on the left.
        val view = StripViewport(layout, a, PageViewport(Offset(50f, 900f), 1f), 1000, 800)
        assertEquals(listOf(IntRect(0, 0, 750, 100), IntRect(50, 140, 650, 640), IntRect(0, 680, 750, 800)), view.sheets)
        assertEquals(IntRect(0, -900, 1000, 640), view.inkArea(a))
        assertEquals(IntRect(0, -900, 1000, 1680), view.inkArea(b))
        assertEquals("drawn on its sheet", IntRect(50, 140, 650, 640), view.partOf(b, ink = IntRect.Zero))
        assertEquals("and over the next", IntRect(50, 140, 650, 720), view.partOf(b, ink = IntRect(100, 600, 200, 720)))
    }

    @Test
    fun `to ink off the screen it is up or down, and sideways only if that lies beside`() {
        val view = StripViewport(layout, a, PageViewport(Offset.Zero, 1f), 1000, 800)
        assertEquals(Offset(0f, 950f), view.wayTo(IntRect(700, 1300, 800, 1400)))
        assertEquals(Offset(650f, 0f), view.wayTo(IntRect(1100, 300, 1200, 500)))
    }

    @Test
    fun `a tool looks on the pages whose ink shows where it is used`() {
        // Pages a, b and c from 0, 104 and 158 of the screen down.
        val view = StripViewport(layout, a, PageViewport(Offset.Zero, .1f), 80, 400)
        fun under(area: IntRect) = ShownPages(view).under(area).joinToString("") { it.pageId }
        assertEquals("ab", under(IntRect(20, 40, 60, 60)))
        assertEquals("abc", under(IntRect(20, 90, 60, 170)))
        assertEquals("a", ShownPages("a", view.viewport).under(IntRect(20, 90, 60, 170)).single().pageId)
    }

    @Test
    fun `another focus shows the same view`() {
        val view = StripViewport(layout, a, PageViewport(Offset(-50f, 700.5f), 1.5f), 1200, 900)
        fun StripViewport.focusedOn(page: PlacedPage) = StripViewport(layout, page, viewportOf(page), width, height)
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
    fun `once more than eight pages fit it is an overview, wherever it is scrolled`() {
        val long = NotebookLayout(List(20) { "$it" to SheetSize(800, 1000) }, gap)
        // Eight pages and their gaps are as high as this view at zoom 0.1.
        fun view(y: Float, zoom: Float) = StripViewport(long, long.pages[5], PageViewport(Offset(0f, y), zoom), 400, 828)
        for (y in listOf(0f, 300f, 900f)) assertEquals(listOf(false, true), listOf(.11f, .09f).map { view(y, it).isOverview })
        assertEquals("a preview as wide as the page shows", 400, view(0f, .5f).previewWidth(long.pages[5]))
        assertEquals("or as in the largest overview", 80, view(0f, .05f).previewWidth(long.pages[5]))
        // Eight of the slides at its end fill the view at zoom 0.193, where only four of its other pages would show.
        val mixed = NotebookLayout(List(100) { "$it" to SheetSize(800, if (it < 80) 1000 else 500) }, gap)
        fun isOverview(zoom: Float) =
            StripViewport(mixed, mixed.pages[0], PageViewport(Offset.Zero, zoom), 400, 828).isOverview
        assertEquals(listOf(false, true), listOf(.2f, .19f).map(::isOverview))
    }

    @Test
    fun `scrolled by whole pixels, every page moves by as many`() {
        val zoom = 1.37f
        var view = StripViewport(layout, a, PageViewport(Offset(-50.3f, 700.7f), zoom), 1200, 900)
        repeat(100) {
            val from = view.onWholePixels()
            val next = StripViewport(layout, a, from.copy(scroll = from.scroll + Offset(3f, -7f) / zoom), 1200, 900)
            for (page in layout.pages) assertEquals(view.onScreen(page).translate(-3, 7), next.onScreen(page))
            view = next
        }
    }

    @Test
    fun `a page far down a long notebook sits to the pixel where the first one would`() {
        val long = NotebookLayout(List(20_000) { "$it" to SheetSize(1404, 1985) }, gap)
        val viewport = PageViewport(Offset(3.25f, 1000.75f), 2f)
        fun seen(index: Int) = StripViewport(long, long.pages[index], viewport, 1404, 1872).run {
            pagesBetween().map { onScreen(it) } to pageAt(1967f).index - index
        }
        assertEquals(seen(1), seen(19_000))
    }
}
