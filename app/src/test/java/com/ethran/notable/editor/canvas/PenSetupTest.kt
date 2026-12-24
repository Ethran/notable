package com.ethran.notable.editor.canvas

import androidx.compose.ui.unit.IntRect
import com.ethran.notable.editor.ToolbarUiState
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.utils.Eraser
import com.onyx.android.sdk.pen.style.StrokeStyle
import org.junit.Assert.assertEquals
import org.junit.Test

class PenSetupTest {

    @Test
    fun theLiveStrokeIsThatOfTheTool_asWideAsItIsOnTheScreen() {
        val state = ToolbarUiState()
        val pen = state.activePenSetting
        assertEquals(pen.strokeSize * 2, state.liveStroke(zoom = 2f).width)
        assertEquals(pen.color, state.liveStroke(zoom = 2f).color)
        assertEquals(state.liveStroke(zoom = 2f), state.copy(mode = Mode.Line).liveStroke(zoom = 2f))
        assertEquals(
            listOf(StrokeStyle.SOFT_ERASER, StrokeStyle.DASH, StrokeStyle.DASH),
            listOf(Eraser.PEN, Eraser.SELECT, Eraser.TRIM)
                .map { state.copy(mode = Mode.Erase, eraser = it).liveStroke(zoom = 2f).style }
        )
    }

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
