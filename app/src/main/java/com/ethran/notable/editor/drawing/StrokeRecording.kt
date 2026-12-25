package com.ethran.notable.editor.drawing

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Picture
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.toOffset
import androidx.core.graphics.createBitmap
import androidx.core.graphics.record
import androidx.core.graphics.toRect
import androidx.core.graphics.withTranslation
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.utils.strokeBounds
import com.ethran.notable.editor.utils.takeTopLeftCornel
import com.ethran.notable.utils.onFailure
import kotlin.math.hypot
import kotlin.math.roundToInt

// A Picture can't tell its size, so it is estimated: a fixed part, even for a dot, and the outline.
// Measured with real handwriting of the fountain pen on a Note Air 4C: 20 KB for an average stroke.
// The pixels of a texture are counted instead, one byte each.
private const val BYTES_PER_STROKE = 1_000L
private const val BYTES_PER_POINT = 130L

/**
 * What a pen drew for a stroke, to draw it again without running the pen, also after it was moved.
 * It holds shapes, sharp at every zoom. A textured pen draws pixels anyway: those are kept as one
 * bitmap, in a twentieth of the memory of the many small ones that the pen stamps.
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
    val bytes: Int = bytesFor(stroke).toInt()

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
            val area = stroke.inkArea()
            val corner = area.takeTopLeftCornel().toOffset()
            val picture = Picture().record(area.width(), area.height()) {
                if (stroke.isTextured) {
                    // Only the opacity: all the ink has the stroke's colour.
                    val texture = createBitmap(area.width(), area.height(), Bitmap.Config.ALPHA_8)
                    penRenderer.drawStroke(Canvas(texture), stroke, -corner).onFailure { return null }
                    // Zoomed without smoothing, like the bitmaps of the pen.
                    val paint = Paint().apply { color = stroke.color; isFilterBitmap = false }
                    drawBitmap(texture, 0f, 0f, paint)
                } else {
                    penRenderer.drawStroke(this, stroke, -corner).onFailure { return null }
                }
            }
            return StrokeRecording(stroke, corner, picture)
        }

        /** About how much memory a recording of [stroke] takes. */
        fun bytesFor(stroke: Stroke): Long = BYTES_PER_STROKE +
            if (stroke.isTextured) stroke.inkArea().let { it.width().toLong() * it.height() }
            else BYTES_PER_POINT * stroke.points.size
    }
}

private val Stroke.isTextured: Boolean
    get() = StrokeStyleRegistry.forPen(pen)?.onyx is OnyxStrokeStyle.Textured

/**
 * Where the pen puts ink for this stroke: within its bounds, which are a pen width around the points.
 * But a tilted textured pen shades with its side. By measurements of both such pens this reaches up to
 * 5 pen widths and 20 pixels further, for a pen lying flat.
 */
private fun Stroke.inkArea(): Rect {
    val area = strokeBounds(this)
    if (isTextured) {
        val flatness = points.maxOfOrNull { hypot((it.tiltX ?: 0) / 90f, (it.tiltY ?: 0) / 90f) } ?: 0f
        val shade = 2 + (5 * size + 20) * flatness * flatness
        area.inset(-shade, -shade)
    }
    return area.toRect()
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
    for (point in points) {
        hash = 31 * hash + (point.x - left).roundToInt()
        hash = 31 * hash + (point.y - top).roundToInt()
        hash = 31 * hash + point.pressure.hashCode()
        hash = 31 * hash + point.tiltX.hashCode()
        hash = 31 * hash + point.tiltY.hashCode()
    }
    return hash
}
