package com.ethran.notable.editor.canvas

import androidx.compose.ui.unit.IntRect
import org.junit.Assert.assertEquals
import org.junit.Test

class PenSetupTest {

    /** The firmware would draw ink over the toolbar, and a tap there would start a stroke. */
    @Test
    fun thePenStaysOffTheToolbar() {
        val sheet = IntRect(100, 20, 900, 980)
        assertEquals(
            PenArea(limit = ScreenArea(100, 80, 900, 980), exclude = ScreenArea(0, 0, 1000, 80)),
            penArea(1000, 1000, sheet, toolbarHeight = 80, toolbarOnTop = true)
        )
        assertEquals(
            PenArea(limit = ScreenArea(100, 20, 900, 920), exclude = ScreenArea(0, 920, 1000, 1000)),
            penArea(1000, 1000, sheet, toolbarHeight = 80, toolbarOnTop = false)
        )
        assertEquals(
            ScreenArea(100, 20, 900, 980),
            penArea(1000, 1000, sheet, toolbarHeight = 0, toolbarOnTop = true).limit
        )
    }
}
