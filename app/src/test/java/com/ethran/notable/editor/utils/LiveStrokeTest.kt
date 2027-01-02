package com.ethran.notable.editor.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveStrokeTest {
    /** A fountain pen's stroke is finished 3 page pixels wider than its size, and written 3 screen pixels wider than asked. */
    @Test
    fun `a fountain pen writes as wide as its stroke is finished, as long as it can`() {
        for (zoom in listOf(0.5f, 1f, 2f)) {
            val live = liveStroke(Pen.FOUNTAIN, size = 5f, zoom)
            assertEquals(penToStroke(Pen.FOUNTAIN), live.style)
            assertEquals("at zoom $zoom", (5 + 3) * zoom, live.width + 3, 0.01f)
        }
    }

    @Test
    fun `zoomed out to a stroke thinner than that, a ballpoint writes a thin one`() {
        val live = liveStroke(Pen.FOUNTAIN, size = 5f, zoom = 0.3f)
        assertEquals(penToStroke(Pen.BALLPEN), live.style)
        assertTrue("${live.width}", live.width < 3)
    }
}
