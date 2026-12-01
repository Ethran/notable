package com.ethran.notable.editor.canvas.shape

import androidx.compose.ui.geometry.Offset
import com.ethran.notable.data.db.MAX_PRESSURE_NORMALIZED
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.editor.canvas.rectify.toPageStrokePoint
import com.ethran.notable.editor.utils.rawInputMaxPressure
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

/** Distance between points in page units; textured pens stamp one texture per point. */
private const val POINT_SPACING = 4f
private const val MIN_SEGMENTS = 72
private const val MAX_SEGMENTS = 1200

/**
 * The circle's outline in page coordinates, closed (the last point is the first), at one pressure
 * all the way round. The preview and the stored stroke both use it, so they look the same.
 */
internal fun circleStrokePoints(circle: Circle, scroll: Offset, zoom: Float): List<StrokePoint> {
    val center = circle.center.toPageStrokePoint(scroll, zoom)
    val radius = circle.radiusPx / zoom
    val pressure = (circle.spec.pressure / rawInputMaxPressure).coerceIn(0f, 1f)
    val segments = ceil(2 * PI * radius / POINT_SPACING).toInt().coerceIn(MIN_SEGMENTS, MAX_SEGMENTS)
    return List(segments + 1) { i ->
        val angle = 2 * PI * (i % segments) / segments
        StrokePoint(
            x = center.x + (radius * cos(angle)).toFloat(),
            y = center.y + (radius * sin(angle)).toFloat(),
            pressure = pressure,
            tiltX = center.tiltX,
            tiltY = center.tiltY,
        )
    }
}

/** [circle] as the stroke it is about to become, for the dry renderer to preview. */
internal fun circlePreviewStroke(circle: Circle, scroll: Offset, zoom: Float): Stroke {
    val points = circleStrokePoints(circle, scroll, zoom)
    return Stroke(
        size = circle.spec.strokeWidth,
        pen = circle.spec.pen,
        color = circle.spec.color,
        maxPressure = MAX_PRESSURE_NORMALIZED,
        top = points.minOf { it.y },
        bottom = points.maxOf { it.y },
        left = points.minOf { it.x },
        right = points.maxOf { it.x },
        points = points,
        pageId = "",
    )
}
