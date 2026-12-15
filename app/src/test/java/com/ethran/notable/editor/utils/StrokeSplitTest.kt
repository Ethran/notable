package com.ethran.notable.editor.utils

import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.model.SimplePointF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StrokeSplitTest {

    // x = 0, 10, ... 100, dt = x, pressure = x / 100
    private val line = (0..10).map {
        StrokePoint(it * 10f, 0f, pressure = it / 10f, tiltX = it * 10, dt = (it * 10).toUShort())
    }

    private fun rect(left: Float, right: Float, top: Float = -5f, bottom: Float = 5f) = listOf(
        SimplePointF(left, top), SimplePointF(right, top),
        SimplePointF(right, bottom), SimplePointF(left, bottom),
    )

    private fun ranges(lasso: List<SimplePointF>, points: List<StrokePoint> = line) =
        splitByLasso(points, lasso).map { Triple(it.from, it.to, it.inside) }

    @Test
    fun `through the middle`() {
        val expected = listOf(
            Triple(0f, 35f, false), Triple(35f, 60f, true), Triple(60f, 100f, false)
        )
        assertEquals(expected, ranges(rect(35f, 60f)))
        assertEquals(0.25f, insideFraction(splitByLasso(line, rect(35f, 60f))), 0.001f)
    }

    @Test
    fun `over one end, fully inside, fully outside`() {
        assertEquals(
            listOf(Triple(0f, 70f, false), Triple(70f, 100f, true)), ranges(rect(70f, 120f))
        )
        assertEquals(listOf(Triple(0f, 100f, true)), ranges(rect(-5f, 120f)))
        assertEquals(listOf(Triple(0f, 100f, false)), ranges(rect(120f, 140f)))
    }

    @Test
    fun `touching the outline does not cut`() {
        val tip = listOf(SimplePointF(40f, -10f), SimplePointF(50f, 0f), SimplePointF(60f, -10f))
        assertEquals(listOf(Triple(0f, 100f, false)), ranges(tip))
        assertEquals(listOf(Triple(0f, 100f, false)), ranges(tip.take(2)))
    }

    @Test
    fun `lying on the outline is outside, on every edge`() {
        val column = line.map { it.copy(x = 0f, y = it.x) }
        assertEquals(listOf(Triple(0f, 100f, false)), ranges(rect(-5f, 120f, top = 0f, bottom = 10f)))
        assertEquals(listOf(Triple(0f, 100f, false)), ranges(rect(-5f, 120f, top = -10f, bottom = 0f)))
        assertEquals(listOf(Triple(0f, 100f, false)), ranges(rect(0f, 10f, -5f, 120f), column))
        assertEquals(listOf(Triple(0f, 100f, false)), ranges(rect(-10f, 0f, -5f, 120f), column))
        assertEquals(listOf(Triple(0f, 100f, true)), ranges(rect(-5f, 120f, top = -1f, bottom = 10f)))
    }

    @Test
    fun `along the outline, then inside`() {
        val hook = listOf(StrokePoint(0f, 0f), StrokePoint(50f, 0f), StrokePoint(50f, 5f))
        assertEquals(
            listOf(Triple(0f, 50f, false), Triple(50f, 55f, true)),
            ranges(rect(-5f, 120f, top = 0f, bottom = 10f), hook)
        )
    }

    @Test
    fun `concave lasso cuts twice`() {
        val u = listOf(
            SimplePointF(20f, -5f), SimplePointF(80f, -5f), SimplePointF(80f, 5f),
            SimplePointF(60f, 5f), SimplePointF(60f, -2f), SimplePointF(40f, -2f),
            SimplePointF(40f, 5f), SimplePointF(20f, 5f),
        )
        assertEquals(listOf(false, true, false, true, false), ranges(u).map { it.third })
        assertEquals(0.4f, insideFraction(splitByLasso(line, u)), 0.001f)
    }

    @Test
    fun `lasso between two samples, far down the page`() {
        val y = 40_000f
        val sparse = listOf(StrokePoint(0f, y), StrokePoint(100f, y))
        val lasso = rect(40f, 50f, y - 5f, y + 5f)
        assertEquals(listOf(false, true, false), ranges(lasso, sparse).map { it.third })
    }

    @Test
    fun `lasso selection counts the segment between samples and includes exactly half`() {
        val strokes = listOf(Stroke(
            size = 2f, pen = Pen.BALLPEN, top = -2f, bottom = 2f, left = -2f, right = 102f,
            points = listOf(line.first(), line.last()), pageId = "page",
        ))
        val narrow = rect(40f, 60f)
        assertEquals(strokes, selectStrokesInLasso(strokes, narrow, LassoMode.TOUCH))
        assertTrue(selectStrokesInLasso(strokes, narrow, LassoMode.INSIDE).isEmpty())
        assertEquals(strokes, selectStrokesInLasso(strokes, rect(25f, 75f), LassoMode.INSIDE))
    }

    @Test
    fun `dot is inside or outside`() {
        val dot = listOf(StrokePoint(1f, 1f))
        assertEquals(1f, insideFraction(splitByLasso(dot, rect(0f, 5f))), 0f)
        assertEquals(0f, insideFraction(splitByLasso(dot, rect(10f, 15f))), 0f)
    }

    @Test
    fun `slice interpolates its ends and restarts dt`() {
        val piece = line.slicePath(35f, 60f, line.cumulativeDistances())
        assertEquals(listOf(35f, 40f, 50f, 60f), piece.map { it.x })
        assertEquals(listOf(0, 5, 15, 25), piece.map { it.dt!!.toInt() })
        assertEquals(0.35f, piece.first().pressure!!, 0.001f)
        assertEquals(35, piece.first().tiltX)
        assertNull(piece.first().tiltY)
    }

    @Test
    fun `slice from the start ends on a sample`() {
        val piece = line.slicePath(0f, 50f, line.cumulativeDistances())
        assertEquals(listOf(0f, 10f, 20f, 30f, 40f, 50f), piece.map { it.x })
        assertEquals(listOf(0, 10, 20, 30, 40, 50), piece.map { it.dt!!.toInt() })
    }

    @Test
    fun `stroke the lasso does not reach is decided from its bounds`() {
        val stroke = Stroke(
            size = 2f, pen = Pen.BALLPEN, top = -2f, bottom = 2f, left = -2f, right = 102f,
            points = line, pageId = "page",
        )
        val around = Lasso(rect(-5f, 120f))
        val away = Lasso(rect(120f, 140f))
        val across = Lasso(rect(35f, 60f))
        assertEquals(true, around.sideOf(stroke))
        assertEquals(false, away.sideOf(stroke))
        assertNull(across.sideOf(stroke))
        assertEquals(1f, insideFraction(stroke, around), 0f)
        assertEquals(0f, insideFraction(stroke, away), 0f)
        assertEquals(0.25f, insideFraction(stroke, across), 0.001f)
    }

    @Test
    fun `stroke thinner than the outline tolerance near an edge is split, not decided from its bounds`() {
        val stroke = Stroke(
            size = 0.01f, pen = Pen.BALLPEN, top = 0.04f, bottom = 10.01f, left = 9.99f, right = 10.01f,
            points = listOf(StrokePoint(10f, 0.05f), StrokePoint(10f, 10f)), pageId = "page",
        )
        val lasso = Lasso(rect(0f, 100f, top = 0f, bottom = 100f))
        assertNull(lasso.sideOf(stroke))
        assertEquals(1f, insideFraction(stroke, lasso), 0f)
    }

    @Test
    fun `lasso knows its bounds and which strokes they overlap`() {
        val lasso = Lasso(rect(35f, 60f))
        assertEquals(listOf(35f, -5f, 60f, 5f), listOf(lasso.left, lasso.top, lasso.right, lasso.bottom))
        fun stroke(left: Float, right: Float) = Stroke(
            size = 2f, pen = Pen.BALLPEN, top = -2f, bottom = 2f, left = left, right = right,
            points = listOf(StrokePoint(left, 0f), StrokePoint(right, 0f)), pageId = "page",
        )
        assertTrue(lasso.overlaps(stroke(0f, 40f)))
        assertTrue(!lasso.overlaps(stroke(61f, 80f)))
        assertTrue(!lasso.overlaps(stroke(0f, 35f)))
    }

    @Test
    fun `many crossings, more than the buffer starts with`() {
        val zigzag = (0..40).map { StrokePoint(it * 5f, if (it % 2 == 0) -10f else 10f) }
        val spans = splitByLasso(zigzag, rect(-5f, 205f))
        assertEquals(81, spans.size)
        assertEquals(40, spans.count { it.inside })
        assertTrue(spans.zipWithNext().all { (a, b) -> a.to == b.from && a.inside != b.inside })
        assertEquals(0.5f, insideFraction(spans), 0.001f)
    }

    @Test
    fun `cut on a sample preserves its pressure even when the previous sample has none`() {
        val points = listOf(StrokePoint(0f, 0f), StrokePoint(10f, 0f, pressure = 0.8f))
        val piece = points.slicePath(5f, 10f, points.cumulativeDistances())
        assertNull(piece.first().pressure)
        assertEquals(points.last(), piece.last())
    }

    @Test
    fun `slice keeps absent channels absent`() {
        val bare = line.map { StrokePoint(it.x, it.y) }
        val piece = bare.slicePath(35f, 60f, bare.cumulativeDistances())
        assertTrue(piece.all { it.pressure == null && it.tiltX == null && it.dt == null })
    }
}
