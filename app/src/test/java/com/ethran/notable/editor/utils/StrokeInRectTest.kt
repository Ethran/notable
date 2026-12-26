package com.ethran.notable.editor.utils

import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.toStrokePoints
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class StrokeInRectTest {

    private fun stroke(vararg xy: Pair<Float, Float>): Stroke {
        val points = xy.map { (x, y) -> StrokePoint(x = x, y = y) }
        return Stroke(
            id = "s",
            size = 3f,
            pen = Pen.BALLPEN,
            color = 0xFF000000.toInt(),
            top = points.minOf { it.y },
            bottom = points.maxOf { it.y },
            left = points.minOf { it.x },
            right = points.maxOf { it.x },
            points = points.toStrokePoints(),
            pageId = "p",
            createdAt = Date(0),
            updatedAt = Date(0),
        )
    }

    @Test
    fun rect_in_empty_corner_of_bounding_box_misses_diagonal() {
        val diagonal = stroke(0f to 0f, 50f to 50f, 100f to 100f)
        assertFalse(strokeTouchesRect(diagonal, 70f, 0f, 100f, 30f))
    }

    @Test
    fun point_inside_rect_hits() {
        val diagonal = stroke(0f to 0f, 50f to 50f, 100f to 100f)
        assertTrue(strokeTouchesRect(diagonal, 40f, 40f, 60f, 60f))
    }

    @Test
    fun segment_crossing_rect_hits_with_both_ends_outside() {
        val line = stroke(0f to 50f, 100f to 50f)
        assertTrue(strokeTouchesRect(line, 40f, 40f, 60f, 60f))
    }
}
