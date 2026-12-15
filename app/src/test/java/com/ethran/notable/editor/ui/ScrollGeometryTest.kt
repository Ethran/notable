package com.ethran.notable.editor.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScrollGeometryTest {
    @Test
    fun tapsOutsideEnlargedThumbStopAtPageEdges() {
        val geometry = ScrollGeometry(end = 1000f, onSheet = true, scroll = 450f, zoom = 1f, visible = 100f)
        val thumb = requireNotNull(geometry.thumb(minSize = 0.25f))

        assertNull(thumb.tapScroll(0.4f))
        assertEquals(450f, thumb.tapScroll(0f))
        assertEquals(-450f, thumb.tapScroll(1f))
    }

    @Test
    fun draggingBackFromBeyondContentKeepsTheSameHandleRange() {
        val geometry = ScrollGeometry(
            end = 600f, onSheet = false, scroll = 200f, zoom = 2f, visible = 400f, reach = 1200f,
        )

        assertEquals(HandleScale(progress = 0.25f, spanPx = 1600f), geometry.handle(held = true))
    }
}
