package com.ethran.notable.editor.drawing.onyx

import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.toStrokePoints
import com.ethran.notable.editor.utils.Pen
import org.junit.Assert.assertEquals
import org.junit.Test

class OnyxStrokeRendererTest {

    private fun touchPoint(point: StrokePoint) = OnyxStrokeRenderer.strokeToTouchPoints(
        Stroke(
            size = 5f, pen = Pen.CHARCOAL, top = 0f, bottom = 5f, left = 0f, right = 5f,
            points = listOf(point).toStrokePoints(), pageId = "page",
        )
    ).single()

    @Test
    fun `the pens get every value of a point`() {
        val touch = touchPoint(StrokePoint(x = 1f, y = 2f, pressure = 0.5f, tiltX = 3, tiltY = -4))
        assertEquals(
            listOf(1f, 2f, 0.5f, 5f, 3, -4),
            listOf(touch.x, touch.y, touch.pressure, touch.size, touch.tiltX, touch.tiltY)
        )
        assertEquals("pressure where none is stored", 1f, touchPoint(StrokePoint(1f, 2f)).pressure)
    }
}
