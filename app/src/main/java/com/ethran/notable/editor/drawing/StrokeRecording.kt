package com.ethran.notable.editor.drawing

import android.graphics.Canvas
import android.graphics.Picture
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.toOffset
import androidx.core.graphics.record
import androidx.core.graphics.toRect
import androidx.core.graphics.withTranslation
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.utils.strokeBounds
import com.ethran.notable.editor.utils.takeTopLeftCornel
import com.ethran.notable.utils.onFailure
import kotlin.math.roundToInt

// A Picture can't tell its size, so it is estimated: a fixed part, even for a dot, and the outline.
// Measured with real handwriting of the fountain pen on a Note Air 4C: 20 KB for an average stroke.
private const val BYTES_PER_STROKE = 1_000
private const val BYTES_PER_POINT = 130

/**
 * What a pen drew for a stroke, to draw it again without running the pen, also after it was moved.
 * It holds shapes, not pixels, so it is sharp at every zoom.
 */
internal class StrokeRecording private constructor(
    stroke: Stroke,
    corner: Offset,
    private val picture: Picture,
) {
    private val look = stroke.look()

    // From the stroke's corner to the picture's, which is on a whole pixel: at a fraction of one,
    // the edges of the stroke would be shaded differently.
    private val inset = Offset(corner.x - stroke.left, corner.y - stroke.top)

    /** About how much memory this takes. */
    val bytes: Int = bytesFor(stroke)

    /** Whether [stroke] still looks as recorded, wherever it lies now. */
    fun shows(stroke: Stroke): Boolean = look == stroke.look()

    /** Draws [stroke], which this [shows], as [StrokeRenderer.drawStroke] does. */
    fun draw(canvas: Canvas, stroke: Stroke, offset: Offset) =
        canvas.withTranslation(stroke.left + inset.x + offset.x, stroke.top + inset.y + offset.y) {
            drawPicture(picture)
        }

    companion object {
        /** Runs the pen for [stroke] and records what it draws. Returns null if the pen fails. */
        fun record(stroke: Stroke, penRenderer: StrokeRenderer): StrokeRecording? {
            val area = strokeBounds(stroke).toRect()
            val corner = area.takeTopLeftCornel().toOffset()
            val picture = Picture().record(area.width(), area.height()) {
                penRenderer.drawStroke(this, stroke, -corner).onFailure { return null }
            }
            return StrokeRecording(stroke, corner, picture)
        }

        /** About how much memory a recording of [stroke] takes. */
        fun bytesFor(stroke: Stroke): Int = BYTES_PER_STROKE + BYTES_PER_POINT * stroke.points.size
    }
}

/**
 * A hash of all that a pen draws this stroke from, except its place: the points are measured from its
 * corner. In whole pixels, because a move changes the last digits of the coordinates.
 *
 * Some strokes get another hash although they look the same, and the pen runs once more for them:
 * - Few moved strokes: hardly any within a page, 3 of 100 after a move by 12,000 pixels. A coordinate
 *   near the middle between two pixels can round the other way after the move.
 * - Strokes written since their page was loaded, when it is loaded again. The database stores their
 *   points less exactly.
 */
private fun Stroke.look(): Int {
    var hash = 31 * (31 * pen.hashCode() + size.hashCode()) + color
    for (i in points.indices) {
        hash = 31 * hash + (points.xs[i] - left).roundToInt()
        hash = 31 * hash + (points.ys[i] - top).roundToInt()
    }
    hash = 31 * hash + points.pressures.contentHashCode()
    hash = 31 * hash + points.tiltXs.contentHashCode()
    return 31 * hash + points.tiltYs.contentHashCode()
}
