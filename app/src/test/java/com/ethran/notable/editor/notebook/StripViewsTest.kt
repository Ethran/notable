package com.ethran.notable.editor.notebook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.PageViewport
import org.junit.Assert.assertEquals
import org.junit.Test

class StripViewsTest {
    // 0..1000, 1040..2040 and so on, the third page narrower. A view as wide as a page, and as high.
    private val layout = NotebookLayout(
        List(6) { "$it" to SheetSize(if (it == 2) 600 else 800, 1000) }, gap = 40,
    )
    private val size = IntSize(800, 1000)

    private fun viewsOf(page: Int) = StripViews(layout, layout.pages[page], size)
    private fun view(page: Int, x: Float, y: Float, zoom: Float) = viewsOf(page).at(PageViewport(Offset(x, y), zoom))

    @Test
    fun `the strip opens where the page was left, unless the page is off the screen there`() {
        assertEquals(PageViewport(Offset(0f, -300f), 1f), viewsOf(3).opened(Offset(0f, -300f), 1f).viewport)
        // Left zoomed out, with the page near the bottom of the screen.
        assertEquals(PageViewport(Offset.Zero, 1f), viewsOf(3).opened(Offset(0f, -2500f), 1f).viewport)
    }

    @Test
    fun `a page turn keeps the zoom and the place across the pages`() {
        val turned = viewsOf(2).turned(view(1, x = 250f, y = 700f, zoom = 2f))
        assertEquals("the narrower page starts 100 further in", PageViewport(Offset(150f, 0f), 2f), turned.viewport)
        assertEquals("2", turned.focus.pageId)
    }

    @Test
    fun `a page picked shows fitted, from its top or, at the end, as far up as the strip goes`() {
        assertEquals(PageViewport(Offset.Zero, 1f), viewsOf(3).picked(fitZoom = 1f).viewport)
        val last = viewsOf(5).picked(fitZoom = 0.5f)
        // Two views of its height fit the screen, so the page before it shows as well.
        assertEquals(-1000f, last.viewport.scroll.y)
        assertEquals(listOf("4", "5"), last.pagesBetween().map { it.pageId })
    }
}
