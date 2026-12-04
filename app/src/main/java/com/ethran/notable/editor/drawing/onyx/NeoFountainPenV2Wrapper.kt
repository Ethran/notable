package com.ethran.notable.editor.drawing.onyx

import android.graphics.Canvas
import android.graphics.Paint
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.NeoFountainPenWrapper
import com.onyx.android.sdk.pen.NeoPenRender
import com.onyx.android.sdk.pen.utils.FountainShapes
import io.shipbook.shipbooksdk.ShipBook

private val logger = ShipBook.getLogger("NeoFountainPenV2Wrapper")


private data class FountainKey(val width: Float, val rounded: Boolean, val renderScale: Float)

object NeoFountainPenV2Wrapper {

    fun drawStroke(
        canvas: Canvas,
        paint: Paint,
        points: List<TouchPoint>,
        strokeWidth: Float,
        maxTouchPressure: Float,
        rounded: Boolean,
        renderScale: Float,
    ) {
        if (points.size < 2) {
            logger.e("Drawing strokes failed: Not enough points")
            return
        }

        // Fountain V2 requires normalized pressure. Copy before normalizing legacy points.
        val renderPoints = if (maxTouchPressure == 1f || maxTouchPressure <= 0f) points
        else points.map { p -> TouchPoint(p).apply { pressure /= maxTouchPressure } }

        val scale = if (rounded) renderScale else 1f
        if (rounded) {
            paint.isAntiAlias = true
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeJoin = Paint.Join.ROUND
        }

        // Rounded ink uses BOOX's variable-width segments. Notable stores widths at unit scale.
        val rendered = NeoPenPool.pool.use(
            key = FountainKey(strokeWidth, rounded, scale),
            create = {
                FountainShapes.createNeoPenV2(
                    strokeWidth,                                  // width
                    NeoFountainPenWrapper.MIN_FOUNTAIN_PEN_WIDTH, // minWidth
                    1f / scale,                                   // displayScaleX
                    1f / scale,                                   // displayScaleY
                    scale,                                        // scalePrecision
                    1.0f,                                         // createScale
                    null,                                         // pressureSensitivity -> default 0.3
                    rounded,                                      // fastMode
                    if (rounded) 0.2f else null,                   // smoothLevel
                )
            },
        ) { neoPen ->
            // render() runs the full onTouchDown/onTouchMove/onTouchDone pipeline including
            // the trailing prediction segment; this is required for complete stroke coverage.
            NeoPenRender(neoPen).render(canvas, paint, renderPoints)
        }
        if (rendered == null) logger.e("Drawing strokes failed: Pen creation failed")
    }

}
