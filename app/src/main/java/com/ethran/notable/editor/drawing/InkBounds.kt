package com.ethran.notable.editor.drawing

import android.graphics.Rect
import androidx.core.graphics.toRect
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.strokeBounds
import kotlin.math.ceil
import kotlin.math.floor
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

/**
 * Where [stroke] can have ink at most, to find the strokes in an area. Every redraw does this for the
 * whole page, and [inkBounds] would read all its points each time.
 */
fun largestInkBounds(stroke: Stroke): Rect =
    boundsWithShade(stroke, largestShade(stroke.pen, stroke.size))

/** How far beside its bounds a stroke of [width] can be shaded: by a pencil or charcoal held flat. */
fun largestShade(pen: Pen, width: Float): Float =
    if (pen.isTextured) shade(width, flatness = 1f) else 0f

// Measured with both pens. The flatness is 0 for an upright pen and 1 for one lying flat.
private const val SHADE_BASE = 2f
private const val SHADE_WIDTH_FACTOR = 5f
private const val SHADE_FLATNESS_CONST = 20f

private fun shade(width: Float, flatness: Float): Float =
    SHADE_BASE + (SHADE_WIDTH_FACTOR * width + SHADE_FLATNESS_CONST) * flatness.pow(2)

private fun boundsWithShade(stroke: Stroke, shade: Float): Rect =
    strokeBounds(stroke).apply { inset(-shade, -shade) }.toRect()

private fun Stroke.flatness(): Float {
    var flatness = 0f
    for (i in points.indices) flatness = maxOf(flatness, hypot(points.tiltXOrZero(i) / 90f, points.tiltYOrZero(i) / 90f))
    return flatness.coerceAtMost(1f)
}

/**
 * Cached pen-aware geometry for previewing strokes scaled about ([anchorX], [anchorY]) in
 * un-displaced page coordinates. Splits textured shade into its linear width term and constant
 * flatness term so live previews match [inkBounds] on commit without per-frame allocations.
 */
internal class StrokeScaleBounds(
    val anchorX: Float,
    val anchorY: Float,
    private val margin: Float,
    // Packed 5 floats per stroke: [linLeft, linTop, linRight, linBottom, constPad].
    private val data: FloatArray,
) {
    fun leftAt(factor: Float): Float {
        if (data.isEmpty()) return anchorX - margin
        var best = Float.POSITIVE_INFINITY
        var i = 0
        while (i < data.size) {
            val v = floor(anchorX + data[i] * factor - data[i + CONST_OFFSET])
            if (v < best) best = v
            i += STRIDE
        }
        return best - margin
    }

    fun topAt(factor: Float): Float {
        if (data.isEmpty()) return anchorY - margin
        var best = Float.POSITIVE_INFINITY
        var i = 0
        while (i < data.size) {
            val v = floor(anchorY + data[i + TOP_OFFSET] * factor - data[i + CONST_OFFSET])
            if (v < best) best = v
            i += STRIDE
        }
        return best - margin
    }

    fun rightAt(factor: Float): Float {
        if (data.isEmpty()) return anchorX + margin
        var best = Float.NEGATIVE_INFINITY
        var i = 0
        while (i < data.size) {
            val v = ceil(anchorX + data[i + RIGHT_OFFSET] * factor + data[i + CONST_OFFSET])
            if (v > best) best = v
            i += STRIDE
        }
        return best + margin
    }

    fun bottomAt(factor: Float): Float {
        if (data.isEmpty()) return anchorY + margin
        var best = Float.NEGATIVE_INFINITY
        var i = 0
        while (i < data.size) {
            val v = ceil(anchorY + data[i + BOTTOM_OFFSET] * factor + data[i + CONST_OFFSET])
            if (v > best) best = v
            i += STRIDE
        }
        return best + margin
    }

    private companion object {
        const val TOP_OFFSET = 1
        const val RIGHT_OFFSET = 2
        const val BOTTOM_OFFSET = 3
        const val CONST_OFFSET = 4
        const val STRIDE = 5
    }
}

/** Precomputes [StrokeScaleBounds] for [strokes] scaled about ([anchorX], [anchorY]) with [margin]. */
internal fun strokeScaleBounds(
    strokes: List<Stroke>,
    anchorX: Float,
    anchorY: Float,
    margin: Int,
): StrokeScaleBounds {
    val data = FloatArray(strokes.size * 5)
    for (index in strokes.indices) {
        val s = strokes[index]
        val base = index * 5
        val textured = s.pen.isTextured
        val f2 = if (textured) s.flatness().pow(2) else 0f
        val linearShade = if (textured) SHADE_WIDTH_FACTOR * s.size * f2 else 0f
        data[base] = s.left - anchorX - linearShade
        data[base + 1] = s.top - anchorY - linearShade
        data[base + 2] = s.right - anchorX + linearShade
        data[base + 3] = s.bottom - anchorY + linearShade
        data[base + 4] = if (textured) SHADE_BASE + SHADE_FLATNESS_CONST * f2 else 0f
    }
    return StrokeScaleBounds(anchorX, anchorY, margin.toFloat(), data)
}
