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
import java.lang.ref.WeakReference

// About what a recording of the fountain pen takes: a fixed part, even for a dot, and its outline.
private const val BYTES_PER_STROKE = 1_000
private const val BYTES_PER_POINT = 50

/**
 * What a pen drew for [stroke], to draw it again without running the pen. It holds shapes, not
 * pixels, so it is sharp at every zoom.
 */
internal class StrokeRecording(stroke: Stroke, penRenderer: StrokeRenderer) {
    // Weak: a recording must not keep the strokes of a page that left memory.
    private val source = WeakReference(stroke)

    // The part of the page that the picture shows.
    private val area = strokeBounds(stroke).toRect()
    private val picture = Picture().record(area.width(), area.height()) {
        penRenderer.drawStroke(this, stroke, -area.takeTopLeftCornel().toOffset())
    }

    /** About how much memory this takes. */
    val bytes: Int = bytesFor(stroke)

    /** Whether this shows [stroke] as it is now. An edit makes a new [Stroke] with the same id. */
    fun isOf(stroke: Stroke): Boolean = source.get() === stroke

    /** Draws the stroke moved by [offset], as [StrokeRenderer.drawStroke] does. */
    fun draw(canvas: Canvas, offset: Offset) =
        canvas.withTranslation(offset.x + area.left, offset.y + area.top) { drawPicture(picture) }

    companion object {
        /** About how much memory a recording of [stroke] takes. */
        fun bytesFor(stroke: Stroke): Int = BYTES_PER_STROKE + BYTES_PER_POINT * stroke.points.size
    }
}
