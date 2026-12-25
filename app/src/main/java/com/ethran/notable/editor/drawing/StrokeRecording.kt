package com.ethran.notable.editor.drawing

import android.graphics.Canvas
import android.graphics.Picture
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.toOffset
import androidx.core.graphics.record
import androidx.core.graphics.toRect
import androidx.core.graphics.withTranslation
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.utils.strokeBounds
import com.ethran.notable.editor.utils.takeTopLeftCornel
import com.ethran.notable.utils.onFailure
import java.lang.ref.WeakReference

// A Picture can't tell its size, so it is estimated: a fixed part, even for a dot, and the outline.
// Measured with real handwriting of the fountain pen on a Note Air 4C: 20 KB for an average stroke.
private const val BYTES_PER_STROKE = 1_000
private const val BYTES_PER_POINT = 130

/**
 * What a pen drew for a stroke, to draw it again without running the pen. It holds shapes, not
 * pixels, so it is sharp at every zoom.
 *
 * @property area The part of the page that [picture] shows.
 */
internal class StrokeRecording private constructor(
    stroke: Stroke,
    private val area: Rect,
    private val picture: Picture,
) {
    // Weak: a recording must not keep the strokes of a page that left memory.
    private val source = WeakReference(stroke)

    /** About how much memory this takes. */
    val bytes: Int = bytesFor(stroke)

    /** Whether this shows [stroke] as it is now. An edit makes a new [Stroke] with the same id. */
    fun isOf(stroke: Stroke): Boolean = source.get() === stroke

    /** Draws the stroke moved by [offset], as [StrokeRenderer.drawStroke] does. */
    fun draw(canvas: Canvas, offset: Offset) =
        canvas.withTranslation(offset.x + area.left, offset.y + area.top) { drawPicture(picture) }

    companion object {
        /** Runs the pen for [stroke] and records what it draws. Returns null if the pen fails. */
        fun record(stroke: Stroke, penRenderer: StrokeRenderer): StrokeRecording? {
            val area = strokeBounds(stroke).toRect()
            val picture = Picture().record(area.width(), area.height()) {
                penRenderer.drawStroke(this, stroke, -area.takeTopLeftCornel().toOffset())
                    .onFailure { return null }
            }
            return StrokeRecording(stroke, area, picture)
        }

        /** About how much memory a recording of [stroke] takes. */
        fun bytesFor(stroke: Stroke): Int = BYTES_PER_STROKE + BYTES_PER_POINT * stroke.points.size
    }
}
