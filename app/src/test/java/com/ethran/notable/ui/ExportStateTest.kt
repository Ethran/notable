package com.ethran.notable.ui

import com.ethran.notable.io.ExportFormat
import com.ethran.notable.io.ExportTarget
import com.ethran.notable.ui.viewmodels.ExportKind
import com.ethran.notable.ui.viewmodels.ExportState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportStateTest {

    private val notebook = ExportState(bookId = "b", pageId = "p4", pageIds = List(12) { "p${it + 1}" })

    @Test
    fun `tapped pages and the range field show the same selection`() {
        val tapped = notebook.withSelection(setOf(4)).toggled(5).toggled(6)
        assertEquals("4-6", tapped.rangeText)
        assertEquals(ExportTarget.Book("b", setOf(4, 5, 6)), tapped.target)

        val typed = tapped.withRangeText("1-3, 10")
        assertEquals(setOf(1, 2, 3, 10), typed.selected)
    }

    @Test
    fun `a range naming pages the notebook lacks keeps the selection but exports nothing`() {
        val state = notebook.withSelection(setOf(4)).withRangeText("3-20")
        assertEquals(setOf(4), state.selected)
        assertNull(state.target)
        assertNull(notebook.withSelection(emptySet()).target)
    }

    @Test
    fun `every page selected exports the whole notebook, a quick page just its page`() {
        assertEquals(ExportTarget.Book("b"), notebook.withSelection((1..12).toSet()).target)
        assertEquals(ExportTarget.Page("q"), ExportState(bookId = null, pageId = "q").target)
    }

    @Test
    fun `images export in the chosen image type`() {
        val state = notebook.copy(kind = ExportKind.IMAGES)
        assertEquals(ExportFormat.PNG, state.format)
        assertEquals(ExportFormat.JPEG, state.copy(imageFormat = ExportFormat.JPEG).format)
    }

    @Test
    fun `Xopp leaves the background out without changing the choice made for the other formats`() {
        assertTrue(notebook.exportsBackground)
        val xopp = notebook.copy(kind = ExportKind.XOPP)
        assertFalse(xopp.exportsBackground)
        assertTrue(xopp.copy(kind = ExportKind.PDF).exportsBackground)
        assertFalse(notebook.copy(includeBackground = false).exportsBackground)
    }
}
