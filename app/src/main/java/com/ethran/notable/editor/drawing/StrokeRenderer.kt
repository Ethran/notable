package com.ethran.notable.editor.drawing

import android.graphics.Canvas
import android.graphics.Path
import androidx.compose.ui.geometry.Offset
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.drawing.onyx.OnyxStrokeRenderer
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.DomainError

/**
 * The dry-ink seam: turns a persisted stroke into pixels. Everything between the DB and a
 * renderer speaks StrokePoint; renderer-specific types (e.g. Onyx TouchPoint) stay inside
 * the implementation.
 */
interface StrokeRenderer {
    /** Draws [stroke] moved by [offset]. Logs a failure, so the result may be ignored. */
    @IgnorableReturnValue
    fun drawStroke(canvas: Canvas, stroke: Stroke, offset: Offset): AppResult<Unit, DomainError>

    /**
     * The shapes of [stroke] moved by [offset], if filling them one after the other with its colour is
     * all that [drawStroke] does, and [Path.op] can merge them. Null for other pens, or if the pen fails.
     */
    fun shapesOf(stroke: Stroke, offset: Offset): List<Path>? = null
}

object StrokeRenderers {
    /**
     * The single place the dry-ink renderer is chosen. The Onyx pen wrappers are plain
     * canvas code and run on every device, so this renderer is safe as the default.
     */
    val current: StrokeRenderer = OnyxStrokeRenderer
}
