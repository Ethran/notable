package com.ethran.notable.editor.utils

import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.model.SimplePointF
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Cuts closer than this (px) are treated as one. */
private const val MIN_SPAN = 0.1f

/** A run of a stroke, as lengths along its path, wholly inside or outside a lasso. */
data class StrokeSpan(val from: Float, val to: Float, val inside: Boolean)

/** [points] cut where they cross [lasso] (closed implicitly), in drawing order. */
fun splitByLasso(
    points: List<StrokePoint>,
    lasso: List<SimplePointF>,
    cumulative: FloatArray = points.cumulativeDistances(),
): List<StrokeSpan> {
    if (points.isEmpty()) return emptyList()
    val total = cumulative.last()
    val edges = lasso.edgesNear(points)
    // No lasso edge near the stroke: it is wholly inside or outside.
    if (edges.isEmpty()) {
        return listOf(StrokeSpan(0f, total, lasso.encloses(points.pointAt(total / 2, cumulative))))
    }
    val cuts = mutableListOf(0f)
    for (cut in lassoCrossings(points, edges, cumulative).sorted()) {
        if (cut - cuts.last() >= MIN_SPAN && total - cut >= MIN_SPAN) cuts.add(cut)
    }
    cuts.add(total)

    val spans = mutableListOf<StrokeSpan>()
    cuts.zipWithNext { from, to ->
        val inside = lasso.encloses(points.pointAt((from + to) / 2, cumulative))
        val previous = spans.lastOrNull()
        if (previous?.inside == inside) spans[spans.lastIndex] = previous.copy(to = to)
        else spans.add(StrokeSpan(from, to, inside))
    }
    return spans
}

/** Share of the stroke's length inside the lasso, 0..1; 0 or 1 for a dot. */
fun insideFraction(spans: List<StrokeSpan>): Float {
    val total = spans.sumOf { (it.to - it.from).toDouble() }
    if (total <= 0.0) return if (spans.any { it.inside }) 1f else 0f
    return (spans.filter { it.inside }.sumOf { (it.to - it.from).toDouble() } / total).toFloat()
}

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
private fun List<StrokePoint>.pointAt(distance: Float, cumulative: FloatArray): StrokePoint {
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

private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

private fun lerpOrNull(a: Float?, b: Float?, t: Float) =
    if (a == null || b == null) null else lerp(a, b, t)

/** The lasso's edges whose bounds overlap those of [points]. */
private fun List<SimplePointF>.edgesNear(points: List<StrokePoint>): List<Pair<SimplePointF, SimplePointF>> {
    if (size < 3) return emptyList()
    var left = Float.MAX_VALUE
    var right = -Float.MAX_VALUE
    var top = Float.MAX_VALUE
    var bottom = -Float.MAX_VALUE
    for (p in points) {
        left = min(left, p.x)
        right = max(right, p.x)
        top = min(top, p.y)
        bottom = max(bottom, p.y)
    }
    val edges = mutableListOf<Pair<SimplePointF, SimplePointF>>()
    var c = last()
    for (d in this) {
        if (max(c.x, d.x) >= left && min(c.x, d.x) <= right &&
            max(c.y, d.y) >= top && min(c.y, d.y) <= bottom
        ) edges.add(c to d)
        c = d
    }
    return edges
}

/** Lengths along the path where it crosses [edges], unsorted. */
private fun lassoCrossings(
    points: List<StrokePoint>, edges: List<Pair<SimplePointF, SimplePointF>>, cumulative: FloatArray
): List<Float> {
    val crossings = mutableListOf<Float>()
    for (i in 1 until points.size) {
        val a = points[i - 1]
        val b = points[i]
        val left = min(a.x, b.x)
        val right = max(a.x, b.x)
        val top = min(a.y, b.y)
        val bottom = max(a.y, b.y)
        for ((c, d) in edges) {
            val apart = max(c.x, d.x) < left || min(c.x, d.x) > right ||
                    max(c.y, d.y) < top || min(c.y, d.y) > bottom
            if (!apart) {
                crossingFraction(a, b, c, d)?.let {
                    crossings.add(lerp(cumulative[i - 1], cumulative[i], it))
                }
            }
        }
    }
    return crossings
}

/** Where segment ab meets cd, as a fraction of ab; null if they don't or are parallel. */
private fun crossingFraction(
    a: StrokePoint, b: StrokePoint, c: SimplePointF, d: SimplePointF
): Float? {
    val abX = b.x - a.x
    val abY = b.y - a.y
    val cdX = d.x - c.x
    val cdY = d.y - c.y
    val cross = abX * cdY - abY * cdX
    if (cross == 0f) return null
    val t = ((c.x - a.x) * cdY - (c.y - a.y) * cdX) / cross
    val u = ((c.x - a.x) * abY - (c.y - a.y) * abX) / cross
    return t.takeIf { t in 0f..1f && u in 0f..1f }
}

/** Non-zero winding test. */
private fun List<SimplePointF>.encloses(p: StrokePoint): Boolean {
    if (size < 3) return false
    var winding = 0
    var a = last()
    for (b in this) {
        val side = (b.x - a.x) * (p.y - a.y) - (p.x - a.x) * (b.y - a.y)
        if (a.y <= p.y && b.y > p.y && side > 0) winding++
        else if (a.y > p.y && b.y <= p.y && side < 0) winding--
        a = b
    }
    return winding != 0
}
