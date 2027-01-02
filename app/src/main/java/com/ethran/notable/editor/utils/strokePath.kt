package com.ethran.notable.editor.utils

import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.StrokePoints
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Whether [test] is true for any point. Unlike `any`, it makes no objects, so that erasing stays cheap. */
internal inline fun StrokePoints.anyCoordinateMatches(test: (x: Float, y: Float) -> Boolean): Boolean {
    for (i in indices) if (test(x(i), y(i))) return true
    return false
}

/** Distance along the path from the first point to each point. */
internal fun StrokePoints.cumulativeDistances(): FloatArray {
    val distances = FloatArray(size)
    for (i in 1 until size) {
        distances[i] = distances[i - 1] + hypot(x(i) - x(i - 1), y(i) - y(i - 1))
    }
    return distances
}

/** The points between two lengths along the path, their dt starting from 0. */
internal fun List<StrokePoint>.slicePath(
    from: Float, to: Float, cumulative: FloatArray
): List<StrokePoint> {
    val first = pointAt(from, cumulative)
    val startDt = first.dt?.toInt() ?: 0
    val start = cumulative.firstIndexAbove(from)
    val end = cumulative.firstIndexAtLeast(to)
    val piece = ArrayList<StrokePoint>(maxOf(end - start, 0) + 2)
    piece.add(first.shiftDt(startDt))
    for (i in start until end) piece.add(this[i].shiftDt(startDt))
    piece.add(pointAt(to, cumulative).shiftDt(startDt))
    return piece
}

private fun StrokePoint.shiftDt(startDt: Int): StrokePoint {
    if (startDt == 0) return this
    val dt = dt ?: return this
    return copy(dt = (dt.toInt() - startDt).coerceAtLeast(0).toUShort())
}

/** The point [distance] along the path, interpolated. */
internal fun List<StrokePoint>.pointAt(distance: Float, cumulative: FloatArray): StrokePoint {
    val next = cumulative.firstIndexAtLeast(distance).coerceAtMost(lastIndex)
    if (next == 0) return first()
    if (cumulative[next] == distance) return this[next]
    val a = this[next - 1]
    val b = this[next]
    val length = cumulative[next] - cumulative[next - 1]
    if (length <= 0f) return a
    return interpolate(a, b, ((distance - cumulative[next - 1]) / length).coerceIn(0f, 1f))
}

/** The point [t] of the way from [a] to [b]. */
internal fun interpolate(a: StrokePoint, b: StrokePoint, t: Float): StrokePoint =
    a.copy(
        x = lerp(a.x, b.x, t),
        y = lerp(a.y, b.y, t),
        pressure = lerpOrNull(a.pressure, b.pressure, t),
        tiltX = lerpOrNull(a.tiltX?.toFloat(), b.tiltX?.toFloat(), t)?.roundToInt(),
        tiltY = lerpOrNull(a.tiltY?.toFloat(), b.tiltY?.toFloat(), t)?.roundToInt(),
        dt = lerpOrNull(a.dt?.toFloat(), b.dt?.toFloat(), t)?.roundToInt()?.toUShort(),
    )

/** First index whose value is >= [value] in this ascending array, or its size if none. */
private fun FloatArray.firstIndexAtLeast(value: Float): Int {
    var low = 0
    var high = size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (this[mid] < value) low = mid + 1 else high = mid
    }
    return low
}

/** First index whose value is > [value] in this ascending array, or its size if none. */
private fun FloatArray.firstIndexAbove(value: Float): Int {
    var low = 0
    var high = size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (this[mid] <= value) low = mid + 1 else high = mid
    }
    return low
}

internal fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

private fun lerpOrNull(a: Float?, b: Float?, t: Float) =
    if (a == null || b == null) null else lerp(a, b, t)
