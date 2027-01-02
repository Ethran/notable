package com.ethran.notable.editor.notebook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.PageViewport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShownPagesTest {
    /** Four pages, 100 pixels of the screen high each, seen from the second one's top. */
    private val strip = NotebookLayout(listOf("a", "b", "c", "d").map { it to SheetSize(800, 1000) }).let {
        ShownPages(StripViewport(it, it["b"]!!, PageViewport(Offset.Zero, 0.1f), IntSize(80, 300)))
    }

    private fun toCheck(top: Int, bottom: Int) = strip.pagesToCheck(IntRect(0, top, 80, bottom)).joinToString("") { it.pageId }

    @Test
    fun `in a strip, a tool looks at the pages under it and those next to them`() {
        assertEquals("abc", toCheck(10, 90))
        assertEquals("abcd", toCheck(90, 110))
        assertEquals("c", strip.pageAt(150f).pageId)
        assertEquals("past the end, the last one", "d", strip.pageAt(900f).pageId)
    }

    @Test
    fun `each page of a strip has its own viewport`() {
        assertEquals(PageViewport(Offset.Zero, 0.1f), strip["b"]?.viewport)
        assertEquals(PageViewport(Offset(0f, -1000f), 0.1f), strip["c"]?.viewport)
        assertEquals("off the screen", PageViewport(Offset(0f, 1000f), 0.1f), strip["a"]?.viewport)
        assertNull(strip["another"])
    }

    @Test
    fun `a page by itself is the answer wherever it is asked`() {
        val viewport = PageViewport(Offset(0f, 500f), 2f)
        val page = ShownPages("a", viewport, sheet = null)
        assertEquals(listOf(ShownPage("a", viewport, sheet = null)), page.pagesToCheck(IntRect(0, 5000, 10, 5010)))
        assertEquals(ShownPage("a", viewport, sheet = null), page.pageAt(-50f))
        assertEquals(ShownPage("a", viewport, sheet = null), page["a"])
        assertNull(page["b"])
    }
}
