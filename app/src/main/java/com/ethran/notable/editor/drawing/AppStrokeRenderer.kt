package com.ethran.notable.editor.drawing

import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.withTranslation
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.DomainError

/**
 * Onyx-free renderer that draws every pen through plain Canvas path code. Markers use the
 * marker path; all other pens fall back to the ballpen path, so strokes render as flat lines
 * with no pressure or texture. Usable on any device where the Onyx SDK is unavailable.
 */
object AppStrokeRenderer : StrokeRenderer {

    override fun drawStroke(
        canvas: Canvas, stroke: Stroke, offset: Offset
    ): AppResult<Unit, DomainError> {
        val paint = Paint().apply {
            color = stroke.color
            strokeWidth = stroke.size
        }
        val points = stroke.points
        if (points.isEmpty()) return AppResult.Success(Unit)

        // Apply the scroll [offset] as a canvas translation rather than copying every point
        // into a shifted Stroke (see OnyxStrokeRenderer / P15).
        canvas.withTranslation(offset.x, offset.y) {
            // Every pen listed, so a new one is drawn as decided here, not as a ballpoint by default.
            when (stroke.pen) {
                Pen.MARKER -> drawMarkerStroke(canvas, paint, stroke.size, points)
                Pen.BALLPEN, Pen.REDBALLPEN, Pen.GREENBALLPEN, Pen.BLUEBALLPEN, Pen.PENCIL, Pen.BRUSH,
                Pen.FOUNTAIN, Pen.DASHED, Pen.CHARCOAL, Pen.CALLIGRAPHY ->
                    drawBallPenStroke(canvas, paint, stroke.size, points)
            }
        }
        return AppResult.Success(Unit)
    }
}
