package com.ethran.notable.editor.notebook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.OpenPage
import com.ethran.notable.editor.PageViewport
import org.junit.Assert.assertEquals
import org.junit.Test

class StripMovesTest {
    private val size = IntSize(400, 600)

    /** Three pages, the middle one half as wide as the others, saved scrolled down by [savedY]. */
    private fun strip(savedY: Int = 0): NotebookStrip {
        val sheets = listOf(SheetSize(800, 1000), SheetSize(400, 1000), SheetSize(800, 1000))
        val pages = sheets.mapIndexed { i, sheet -> OpenPage("$i", Page(id = "$i", sheet = sheet, positionY = savedY), i) }
        return NotebookStrip("notebook", pages.map { it.pageId }, pages)
    }

    @Test
    fun `opened where it was saved, fitted to the widest page`() {
        val view = strip(savedY = 300).viewOpenedAt("1", FitMode.FIT_TO_WIDTH, size)
        assertEquals(PageViewport(Offset(-200f, 300f), 0.5f), view.viewport)
    }

    @Test
    fun `opened at the top of a page that would be off the screen`() {
        val view = strip(savedY = 1100).viewOpenedAt("0", FitMode.FIT_TO_WIDTH, size)
        assertEquals("0" to 0f, view.focus.pageId to view.viewport.scroll.y)
    }

    @Test
    fun `turned to the top of a page, at the zoom and the place across there are`() {
        val strip = strip()
        val now = StripViewport(strip.layout, strip.placedPage("0"), PageViewport(Offset(150f, 700f), 2f), size)
        assertEquals(PageViewport(Offset(-50f, 0f), 2f), strip.viewTurnedTo("1", now).viewport)
    }
}
