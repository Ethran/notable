package com.ethran.notable.data

import com.ethran.notable.data.datastore.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class LastOpenedPageTest {
    private val reopening =
        AppSettings(version = 1, reopenLastNoteOnLaunch = true, lastOpenedPageId = "p")

    @Test
    fun `recording only happens while reopening is on`() {
        val off = AppSettings(version = 1)
        assertEquals(off, off.withLastOpenedPage("p"))
        assertEquals("p", off.copy(reopenLastNoteOnLaunch = true).withLastOpenedPage("p").lastOpenedPageId)
    }

    @Test
    fun `turning reopening off forgets the saved page`() {
        assertNull(reopening.withReopenLastNote(false).lastOpenedPageId)
        assertFalse(reopening.withReopenLastNote(false).reopenLastNoteOnLaunch)
        assertEquals("p", reopening.withReopenLastNote(true).lastOpenedPageId)
    }
}
