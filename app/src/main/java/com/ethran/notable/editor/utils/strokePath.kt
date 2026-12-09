package com.ethran.notable.editor.utils

import com.ethran.notable.data.db.StrokePoint
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Distance along the path from the first point to each point. */
internal fun List<StrokePoint>.cumulativeDistances(): FloatArray {
    val distances = FloatArray(size)
    for (i in 1 until size) {
        distances[i] = distances[i - 1] + hypot(this[i].x - this[i - 1].x, this[i].y - this[i - 1].y)
    }
    return distances
}

/** The points between two lengths along the path, their dt starting from 0. */
internal fun List<StrokePoint>.slicePath(
    from: Float, to: Float, cumulative: FloatArray
): List<StrokePoint> {
    val piece = mutableListOf(pointAt(from, cumulative))
    forEachIndexed { index, point ->
        if (cumulative[index] > from && cumulative[index] < to) piece.add(point)
    }
    piece.add(pointAt(to, cumulative))

    val startDt = piece.first().dt?.toInt() ?: return piece
    return piece.map { p ->
        p.copy(dt = p.dt?.let { (it.toInt() - startDt).coerceAtLeast(0).toUShort() })
    }
}

/** The point [distance] along the path, interpolated. */
internal fun List<StrokePoint>.pointAt(distance: Float, cumulative: FloatArray): StrokePoint {
    val next = cumulative.indexOfFirst { it >= distance }.takeIf { it >= 0 } ?: lastIndex
    if (next == 0) return first()
    val a = this[next - 1]
    val b = this[next]
    val length = cumulative[next] - cumulative[next - 1]
    if (length <= 0f) return a
    val t = ((distance - cumulative[next - 1]) / length).coerceIn(0f, 1f)
    return a.copy(
        x = lerp(a.x, b.x, t),
        y = lerp(a.y, b.y, t),
        pressure = lerpOrNull(a.pressure, b.pressure, t),
        tiltX = lerpOrNull(a.tiltX?.toFloat(), b.tiltX?.toFloat(), t)?.roundToInt(),
        tiltY = lerpOrNull(a.tiltY?.toFloat(), b.tiltY?.toFloat(), t)?.roundToInt(),
        dt = lerpOrNull(a.dt?.toFloat(), b.dt?.toFloat(), t)?.roundToInt()?.toUShort(),
    )
}

internal fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

private fun lerpOrNull(a: Float?, b: Float?, t: Float) =
    if (a == null || b == null) null else lerp(a, b, t)
