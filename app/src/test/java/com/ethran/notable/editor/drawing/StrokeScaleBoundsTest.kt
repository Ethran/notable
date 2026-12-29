package com.ethran.notable.editor.drawing

import androidx.compose.ui.geometry.Offset
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.toStrokePoints
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.SELECTION_MARGIN
import com.ethran.notable.editor.utils.scaleStroke
import org.junit.Assert.assertEquals
import org.junit.Test

class StrokeScaleBoundsTest {

    private fun stroke(
        pen: Pen,
        size: Float,
        left: Float,
        right: Float,
        top: Float = 100f,
        bottom: Float = 200f,
        tiltX: Int? = null,
    ) = Stroke(
        size = size,
        pen = pen,
        pageId = "page",
        top = top,
        bottom = bottom,
        left = left,
        right = right,
        points = listOf(
            StrokePoint(x = left, y = top, tiltX = tiltX, tiltY = 0),
            StrokePoint(x = right, y = bottom, tiltX = tiltX, tiltY = 0),
        ).toStrokePoints(),
    )

    @Test
    fun texturedPenPreviewBoundsMatchCommitShadeFormula() {
        // Flat pencil (flatness = 1): shade(width) = 2 + (5 * width + 20).
        val pencil = stroke(pen = Pen.PENCIL, size = 2f, left = 100f, right = 200f, tiltX = 90)
        val preview = strokeScaleBounds(listOf(pencil), anchorX = 150f, anchorY = 150f, margin = SELECTION_MARGIN)

        assertEquals(38f, preview.leftAt(1f), 0.001f)
        assertEquals(262f, preview.rightAt(1f), 0.001f)
        // At factor 2, linear part scales (width 2 -> 4), while constant shade (22) and margin (30) stay fixed.
        assertEquals(-22f, preview.leftAt(2f), 0.001f)
        assertEquals(322f, preview.rightAt(2f), 0.001f)
    }

    @Test
    fun mixedPenPreviewMatchesCommitAndStablePivotRestoresOriginalPoints() {
        val pencil = stroke(pen = Pen.PENCIL, size = 4f, left = 96f, right = 204f, tiltX = 90)
        val ballpen = stroke(pen = Pen.BALLPEN, size = 4f, left = 396f, right = 504f)
        val strokes = listOf(pencil, ballpen)

        // Initial ink bounds: pencil [54, 246], ballpen [396, 504] -> with margin 30: [24, 534], centre = 279.
        val initial = strokeScaleBounds(strokes, anchorX = 0f, anchorY = 0f, margin = SELECTION_MARGIN)
        val anchor = Offset((initial.leftAt(1f) + initial.rightAt(1f)) / 2f, (initial.topAt(1f) + initial.bottomAt(1f)) / 2f)
        assertEquals(279f, anchor.x, 0.001f)

        val preview = strokeScaleBounds(strokes, anchorX = anchor.x, anchorY = anchor.y, margin = SELECTION_MARGIN)
        val scaledUp = strokes.map { scaleStroke(it, 2f, anchor) }
        val committed = strokeScaleBounds(scaledUp, anchorX = anchor.x, anchorY = anchor.y, margin = SELECTION_MARGIN)

        assertEquals(committed.leftAt(1f), preview.leftAt(2f), 0.001f)
        assertEquals(committed.rightAt(1f), preview.rightAt(2f), 0.001f)
        assertEquals(committed.topAt(1f), preview.topAt(2f), 0.001f)
        assertEquals(committed.bottomAt(1f), preview.bottomAt(2f), 0.001f)

        // Scaling back down around the preserved anchor restores original stroke coordinates.
        val scaledBack = scaledUp.map { scaleStroke(it, 0.5f, anchor) }
        assertEquals(pencil.left, scaledBack[0].left, 0.001f)
        assertEquals(pencil.points.x(0), scaledBack[0].points.x(0), 0.001f)
        assertEquals(ballpen.right, scaledBack[1].right, 0.001f)
    }
}
