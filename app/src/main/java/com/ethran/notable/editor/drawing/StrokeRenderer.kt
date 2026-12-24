package com.ethran.notable.editor.drawing

import android.graphics.Canvas
import androidx.compose.ui.geometry.Offset
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.drawing.onyx.OnyxStrokeRenderer

/**
 * The dry-ink seam: turns a persisted stroke into pixels. Everything between the DB and a
 * renderer speaks StrokePoint; renderer-specific types (e.g. Onyx TouchPoint) stay inside
 * the implementation.
 */
interface StrokeRenderer {
    /** Returns whether [stroke] was drawn. If not, that is logged here, and it may be another time. */
    @IgnorableReturnValue
    fun drawStroke(canvas: Canvas, stroke: Stroke, offset: Offset): Boolean

    /**
     * About how many bytes a recording of [stroke] takes ([StrokeRecordings]), or null if it is drawn
     * anew every time.
     */
    fun recordedSize(stroke: Stroke): Int? = null
}

object StrokeRenderers {
    /**
     * The single place the dry-ink renderer is chosen. The Onyx pen wrappers are plain
     * canvas code and run on every device, so this renderer is safe as the default.
     */
    val current: StrokeRenderer = OnyxStrokeRenderer
}
