package com.ethran.notable.editor.canvas.shape

import androidx.compose.ui.geometry.Offset
import com.ethran.notable.data.db.MAX_PRESSURE_NORMALIZED
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.editor.canvas.rectify.toPageStrokePoint
import com.ethran.notable.editor.state.Shape
import com.ethran.notable.editor.utils.rawInputMaxPressure
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/** Distance between points in page units; textured pens stamp one texture per point. */
private const val POINT_SPACING = 4f

/** A longer outline spreads its points out beyond this many, */
private const val MAX_POINTS = 1200

/** but never further than this: `drawBallPenStroke` skips points 30 or more apart vertically. */
private const val MAX_SPACING = 20f

private const val MIN_CIRCLE_SEGMENTS = 72

/**
 * [shape]'s outline in page coordinates, closed (the last point is the first), at one pressure all
 * the way round. The preview and the stored stroke both use it, so they look the same.
 */
internal fun shapeStrokePoints(shape: DragShape, scroll: Offset, zoom: Float): List<StrokePoint> {
    val start = shape.a.toPageStrokePoint(scroll, zoom)
    val pressure = (shape.spec.pressure / rawInputMaxPressure).coerceIn(0f, 1f)
    fun point(x: Float, y: Float) = StrokePoint(
        x = x, y = y, pressure = pressure, tiltX = start.tiltX, tiltY = start.tiltY
    )
    return when (shape.shape) {
        Shape.CIRCLE -> {
            val radius = shape.radiusPx / zoom
            val length = (2 * PI * radius).toFloat()
            val segments = max(MIN_CIRCLE_SEGMENTS, segments(length, spacing(length)))
            List(segments + 1) { i ->
                val angle = 2 * PI * (i % segments) / segments
                point(
                    start.x + (radius * cos(angle)).toFloat(),
                    start.y + (radius * sin(angle)).toFloat(),
                )
            }
        }

        Shape.RECTANGLE -> {
            val end = shape.b.toPageStrokePoint(scroll, zoom)
            // From the corner the pen went down on, round to it again; every corner is a point.
            val corners = listOf(
                start.x to start.y, end.x to start.y, end.x to end.y, start.x to end.y,
                start.x to start.y,
            )
            val sides = corners.zipWithNext()
            val spacing = spacing(sides.sumOf { (p, q) -> length(p, q).toDouble() }.toFloat())
            listOf(point(start.x, start.y)) + sides.flatMap { (p, q) ->
                val segments = segments(length(p, q), spacing)
                (1..segments).map { i ->
                    // The corner itself, not a rounded sum, so the outline closes exactly.
                    if (i == segments) return@map point(q.first, q.second)
                    val f = i.toFloat() / segments
                    point(p.first + (q.first - p.first) * f, p.second + (q.second - p.second) * f)
                }
            }
        }
    }
}

private fun length(p: Pair<Float, Float>, q: Pair<Float, Float>) =
    hypot(q.first - p.first, q.second - p.second)

private fun spacing(length: Float) = (length / MAX_POINTS).coerceIn(POINT_SPACING, MAX_SPACING)

private fun segments(length: Float, spacing: Float) = max(1, ceil(length / spacing).toInt())

/** [shape] as the stroke it is about to become, for the dry renderer to preview. */
internal fun shapePreviewStroke(shape: DragShape, scroll: Offset, zoom: Float): Stroke {
    val points = shapeStrokePoints(shape, scroll, zoom)
    return Stroke(
        size = shape.spec.strokeWidth,
        pen = shape.spec.pen,
        color = shape.spec.color,
        maxPressure = MAX_PRESSURE_NORMALIZED,
        top = points.minOf { it.y },
        bottom = points.maxOf { it.y },
        left = points.minOf { it.x },
        right = points.maxOf { it.x },
        points = points,
        pageId = "",
    )
}
