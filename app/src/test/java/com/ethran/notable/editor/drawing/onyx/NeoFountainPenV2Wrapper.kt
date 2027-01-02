package com.ethran.notable.editor.drawing.onyx

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import com.onyx.android.sdk.data.note.TouchPoint
import java.lang.ref.Reference

/** In place of the app's own in `desktopTest`, as the pen's native code needs an ARM processor: a filled outline, as wide as the pressure says. */
object NeoFountainPenV2Wrapper {
    fun drawStroke(canvas: Canvas, paint: Paint, points: List<TouchPoint>, strokeWidth: Float, @Suppress("UNUSED_PARAMETER") maxTouchPressure: Float) {
        if (points.size < 2) return
        fun half(point: TouchPoint) = strokeWidth * (.2f + .3f * (.6f + point.pressure))
        val outline = Path()
        outline.moveTo(points[0].x, points[0].y - half(points[0]))
        for (point in points.drop(1)) outline.lineTo(point.x + half(point) * .6f, point.y - half(point))
        for (point in points.reversed()) outline.lineTo(point.x - half(point) * .6f, point.y + half(point))
        outline.close()
        // Filled only, as the pen's own shapes are: the app merges them and fills the result.
        val ink = Paint(paint).apply { style = Paint.Style.FILL; isAntiAlias = true }
        canvas.drawPath(outline, ink)
        // The garbage collector could free their native part during the draw.
        Reference.reachabilityFence(outline)
        Reference.reachabilityFence(ink)
    }
}
