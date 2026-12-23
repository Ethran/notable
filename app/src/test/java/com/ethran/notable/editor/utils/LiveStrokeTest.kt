package com.ethran.notable.editor.utils

import com.onyx.android.sdk.pen.style.StrokeStyle
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveStrokeTest {
    @Test
    fun `a fountain pen's stroke is as wide while written as once finished`() {
        for (zoom in listOf(0.4f, 0.65f, 1f, 2f)) {
            val live = liveStroke(Pen.FOUNTAIN, 5f, zoom)
            assertEquals("at $zoom", StrokeStyle.FOUNTAIN, live.style)
            // The firmware adds 3 px of the screen; the finished stroke has 3 px of the page more.
            assertEquals("at $zoom", (5f + 3f) * zoom, live.width + 3f, 1e-4f)
        }
    }

    @Test
    fun `zoomed out further than a fountain pen gets thin, a ballpoint shows its stroke`() {
        assertEquals(LiveStroke(StrokeStyle.PENCIL, 1.2f), liveStroke(Pen.FOUNTAIN, 5f, 0.3f))
        assertEquals("never too thin to see", LiveStroke(StrokeStyle.PENCIL, 1f), liveStroke(Pen.FOUNTAIN, 5f, 0.1f))
    }

    @Test
    fun `the other pens scale with the page`() {
        for (pen in Pen.entries - Pen.FOUNTAIN)
            assertEquals(LiveStroke(penToStroke(pen), 2f), liveStroke(pen, 10f, 0.2f))
    }
}
