package com.ethran.notable.editor.drawing

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Picture
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.toOffset
import androidx.core.graphics.createBitmap
import androidx.core.graphics.record
import androidx.core.graphics.withTranslation
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.utils.takeTopLeftCornel
import com.ethran.notable.utils.onFailure
import java.lang.ref.WeakReference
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

    // The stroke compared last. Strokes never change, so its points aren't read again at every draw.
    @Volatile
    private var compared = WeakReference(stroke)

    // From the stroke's corner to the picture's, which is on a whole pixel: at a fraction of one,
    // the edges of the stroke would be shaded differently.
    private val inset = Offset(corner.x - stroke.left, corner.y - stroke.top)

    /** About how much memory this takes. */
    val bytes: Int = bytesFor(stroke).toInt()

    /** Whether [stroke] still looks as recorded, wherever it lies now. */
    fun shows(stroke: Stroke): Boolean {
        if (compared.get() === stroke) return true
        val same = look == stroke.look()
        if (same) compared = WeakReference(stroke)
        return same
    }

    /** Draws [stroke], which this [shows], as [StrokeRenderer.drawStroke] does. */
    fun draw(canvas: Canvas, stroke: Stroke, offset: Offset) =
        canvas.withTranslation(stroke.left + inset.x + offset.x, stroke.top + inset.y + offset.y) {
            drawPicture(picture)
        }

    companion object {
        /**
         * Runs the pen for [stroke] and records what it draws. Returns null if the pen fails or there
         * is no memory for a texture.
         */
        fun record(stroke: Stroke, penRenderer: StrokeRenderer): StrokeRecording? {
            val area = inkBounds(stroke)
            val corner = area.takeTopLeftCornel().toOffset()
            val picture = Picture().record(area.width(), area.height()) {
                if (stroke.pen.isTextured) {
                    // Where the ink is, one byte per pixel. The paint adds the stroke's full colour.
                    val texture = try {
                        createBitmap(area.width(), area.height(), Bitmap.Config.ALPHA_8)
                    } catch (_: OutOfMemoryError) {
                        return null
                    }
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
            if (stroke.pen.isTextured) inkBounds(stroke).let { it.width().toLong() * it.height() }
            else BYTES_PER_POINT * stroke.points.size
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
        hash = 31 * hash + (points.x(i) - left).roundToInt()
        hash = 31 * hash + (points.y(i) - top).roundToInt()
        hash = 31 * hash + points.pressureOrOne(i).hashCode()
        hash = 31 * hash + points.tiltXOrZero(i)
        hash = 31 * hash + points.tiltYOrZero(i)
    }
    return hash
}
