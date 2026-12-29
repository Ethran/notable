package com.ethran.notable.ui

import com.ethran.notable.io.ExportTarget
import com.ethran.notable.ui.viewmodels.ExportKind
import com.ethran.notable.ui.viewmodels.ExportState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportStateTest {
    private val notebook = ExportState(
        bookId = "b",
        pageId = "p4",
        pageIds = List(12) { "p${it + 1}" },
    )

    @Test
    fun rangeTextAndGridStayInSyncAndTargetCapturesPageIds() {
        val typed = notebook.withRangeText("4-5")
        assertEquals(setOf(4, 5), typed.selected)
        assertTrue(typed.isRangeValid)

        val tapped = typed.toggled(6)
        assertEquals("4-6", tapped.rangeText)
        assertEquals(ExportTarget.Book("b", setOf("p4", "p5", "p6")), tapped.target)
    }

    @Test
    fun invalidRangeBlocksExportWithoutLosingSelection() {
        val state = notebook.withSelection(setOf(1, 2)).withRangeText("1-99")
        assertFalse(state.isRangeValid)
        assertNull(state.target)
        assertEquals(setOf(1, 2), state.selected)
    }

    @Test
    fun emptySelectionBlocksExportAndWholeBookDropsFilter() {
        assertNull(notebook.withSelection(emptySet()).target)
        assertEquals(ExportTarget.Book("b"), notebook.withSelection((1..12).toSet()).target)
        assertEquals(ExportTarget.Page("q"), ExportState(bookId = null, pageId = "q").target)
    }

    @Test
    fun backgroundOptionIsDisabledForXoppWithoutForgettingPreference() {
        assertTrue(notebook.canChooseBackground)
        assertTrue(notebook.exportsBackground)

        val xopp = notebook.copy(kind = ExportKind.XOPP)
        assertFalse(xopp.canChooseBackground)
        assertFalse(xopp.exportsBackground)

        val backToPdf = xopp.copy(kind = ExportKind.PDF)
        assertTrue(backToPdf.exportsBackground)
    }
}
