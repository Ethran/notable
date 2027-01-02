package com.ethran.notable.editor.drawing

import android.graphics.Rect
import androidx.core.graphics.toRect
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.imageBoundsInt
import com.ethran.notable.editor.utils.strokeBounds
import kotlin.math.hypot
import kotlin.math.pow

/** Whether this is a pencil or charcoal, which shades with its side when it is tilted. */
internal val Pen.isTextured: Boolean
    get() = StrokeStyleRegistry.forPen(this)?.onyx is OnyxStrokeStyle.Textured

/** Where [stroke] has ink: in its bounds, a pen width around the points, and in the shade beside them. */
fun inkBounds(stroke: Stroke): Rect =
    boundsWithShade(stroke, if (stroke.pen.isTextured) shade(stroke.size, stroke.flatness()) else 0f)

/** Where [strokes] have ink: what to draw again after they were added, changed or removed. */
fun inkBounds(strokes: List<Stroke>): Rect = Rect().apply { strokes.forEach { union(inkBounds(it)) } }

/** Where [content] has ink or images. */
fun contentBounds(content: PageContent): Rect = inkBounds(content.strokes).apply { union(imageBoundsInt(content.images)) }

/**
 * Where [stroke] can have ink at most, to find the strokes in an area. Every redraw does this for the
 * whole page, and [inkBounds] would read all its points each time.
 */
fun largestInkBounds(stroke: Stroke): Rect =
    boundsWithShade(stroke, largestShade(stroke.pen, stroke.size))

/** Where [content] can have ink or images at most, as [largestInkBounds]. */
fun largestContentBounds(content: PageContent): Rect =
    imageBoundsInt(content.images).apply { content.strokes.forEach { union(largestInkBounds(it)) } }

/** How far beside its bounds a stroke of [width] can be shaded: by a pencil or charcoal held flat. */
fun largestShade(pen: Pen, width: Float): Float =
    if (pen.isTextured) shade(width, flatness = 1f) else 0f

// Measured with both pens. The flatness is 0 for an upright pen and 1 for one lying flat.
private fun shade(width: Float, flatness: Float): Float = 2 + (5 * width + 20) * flatness.pow(2)

private fun boundsWithShade(stroke: Stroke, shade: Float): Rect =
    strokeBounds(stroke).apply { inset(-shade, -shade) }.toRect()

private fun Stroke.flatness(): Float {
    var flatness = 0f
    for (i in points.indices) flatness = maxOf(flatness, hypot(points.tiltXOrZero(i) / 90f, points.tiltYOrZero(i) / 90f))
    return flatness.coerceAtMost(1f)
}
