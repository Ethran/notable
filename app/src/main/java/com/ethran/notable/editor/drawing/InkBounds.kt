package com.ethran.notable.editor.drawing

import android.graphics.Rect
import androidx.core.graphics.toRect
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.utils.strokeBounds
import kotlin.math.hypot
import kotlin.math.pow

internal val Stroke.isTextured: Boolean
    get() = StrokeStyleRegistry.forPen(pen)?.onyx is OnyxStrokeStyle.Textured

/**
 * Where [stroke] has ink: within its bounds, which are a pen width around the points. But a tilted
 * textured pen shades with its side. By measurements of both such pens this reaches up to 5 pen
 * widths and 20 pixels further, for a pen lying flat.
 */
fun inkBounds(stroke: Stroke): Rect = boundsWithShade(stroke) { stroke.flatness() }

/** Where [strokes] have ink: what to draw again after they were added, changed or removed. */
fun inkBounds(strokes: List<Stroke>): Rect = Rect().apply { strokes.forEach { union(inkBounds(it)) } }

/** The most that [inkBounds] can be. Quick, because it doesn't look at the points. */
fun largestInkBounds(stroke: Stroke): Rect = boundsWithShade(stroke) { 1f }

private inline fun boundsWithShade(stroke: Stroke, flatness: () -> Float): Rect {
    val area = strokeBounds(stroke)
    if (stroke.isTextured) {
        val shade = 2 + (5 * stroke.size + 20) * flatness().pow(2)
        area.inset(-shade, -shade)
    }
    return area.toRect()
}

/** How far the pen was tilted at most: 0 is upright, 1 lying flat. */
private fun Stroke.flatness(): Float =
    points.maxOfOrNull { hypot((it.tiltX ?: 0) / 90f, (it.tiltY ?: 0) / 90f) }?.coerceAtMost(1f) ?: 0f
