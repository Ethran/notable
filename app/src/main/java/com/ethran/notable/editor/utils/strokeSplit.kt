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

fun splitByLasso(points: List<StrokePoint>, lasso: List<SimplePointF>) =
    splitByLasso(points, Lasso(lasso))

/** [points] cut where they cross [lasso], in drawing order. */
fun splitByLasso(
    points: List<StrokePoint>,
    lasso: Lasso,
    cumulative: FloatArray = points.cumulativeDistances(),
): List<StrokeSpan> {
    if (points.isEmpty()) return emptyList()
    val total = cumulative.last()
    // No lasso edge near the stroke: it is wholly inside or outside.
    if (!lasso.touches(points)) {
        return listOf(StrokeSpan(0f, total, lasso.encloses(points.pointAt(total / 2, cumulative))))
    }
    val cuts = mutableListOf(0f)
    for (cut in lasso.crossings(points, cumulative).sorted()) {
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

/** A closed lasso, its edges bucketed into horizontal bands. Not thread-safe. */
class Lasso(points: List<SimplePointF>) {
    // Edge i runs from point i - 1 (wrapping) to point i.
    private val n = if (points.size < 3) 0 else points.size
    private val xs = FloatArray(n) { points[it].x }
    private val ys = FloatArray(n) { points[it].y }
    private val top = ys.minOrNull() ?: 0f
    private val bandHeight = max(((ys.maxOrNull() ?: 0f) - top) / max(n, 1), 1f)
    private val bands: Array<IntArray>
    private val seen = IntArray(n)
    private var stamp = 0

    init {
        val lists = Array(n) { mutableListOf<Int>() }
        for (e in 0 until n) {
            val c = prev(e)
            for (band in band(min(ys[c], ys[e]))..band(max(ys[c], ys[e]))) lists[band].add(e)
        }
        bands = Array(n) { lists[it].toIntArray() }
    }

    private fun prev(e: Int) = if (e == 0) n - 1 else e - 1

    private fun band(y: Float) = ((y - top) / bandHeight).toInt().coerceIn(0, n - 1)

    private inline fun forEachEdgeNear(
        left: Float, top: Float, right: Float, bottom: Float, action: (Int) -> Unit
    ) {
        if (n == 0) return
        stamp++
        for (band in band(top)..band(bottom)) for (e in bands[band]) {
            if (seen[e] == stamp) continue
            seen[e] = stamp
            val c = prev(e)
            if (max(xs[c], xs[e]) < left || min(xs[c], xs[e]) > right ||
                max(ys[c], ys[e]) < top || min(ys[c], ys[e]) > bottom
            ) continue
            action(e)
        }
    }

    /** Whether any edge comes within the bounds of [points]. */
    fun touches(points: List<StrokePoint>): Boolean {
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
        forEachEdgeNear(left, top, right, bottom) { return true }
        return false
    }

    /** Lengths along the path where it crosses the lasso, unsorted. */
    fun crossings(points: List<StrokePoint>, cumulative: FloatArray): List<Float> {
        val crossings = mutableListOf<Float>()
        for (i in 1 until points.size) {
            val a = points[i - 1]
            val b = points[i]
            forEachEdgeNear(min(a.x, b.x), min(a.y, b.y), max(a.x, b.x), max(a.y, b.y)) { e ->
                crossingFraction(a, b, prev(e), e)?.let {
                    crossings.add(lerp(cumulative[i - 1], cumulative[i], it))
                }
            }
        }
        return crossings
    }

    /** Where segment ab meets edge cd, as a fraction of ab; null if they don't or are parallel. */
    private fun crossingFraction(a: StrokePoint, b: StrokePoint, c: Int, d: Int): Float? {
        val abX = b.x - a.x
        val abY = b.y - a.y
        val cdX = xs[d] - xs[c]
        val cdY = ys[d] - ys[c]
        val cross = abX * cdY - abY * cdX
        if (cross == 0f) return null
        val t = ((xs[c] - a.x) * cdY - (ys[c] - a.y) * cdX) / cross
        val u = ((xs[c] - a.x) * abY - (ys[c] - a.y) * abX) / cross
        return t.takeIf { t in 0f..1f && u in 0f..1f }
    }

    /** Non-zero winding test; a point on the outline is outside. */
    fun encloses(p: StrokePoint): Boolean {
        if (n == 0) return false
        var winding = 0
        for (b in bands[band(p.y)]) {
            val a = prev(b)
            if (onEdge(p, a, b)) return false
            val side = (xs[b] - xs[a]) * (p.y - ys[a]) - (p.x - xs[a]) * (ys[b] - ys[a])
            if (ys[a] <= p.y && ys[b] > p.y && side > 0) winding++
            else if (ys[a] > p.y && ys[b] <= p.y && side < 0) winding--
        }
        return winding != 0
    }

    /** Whether [p] is within [MIN_SPAN] of edge ab. */
    private fun onEdge(p: StrokePoint, a: Int, b: Int): Boolean {
        val dx = xs[b] - xs[a]
        val dy = ys[b] - ys[a]
        val lengthSq = dx * dx + dy * dy
        val t = if (lengthSq == 0f) 0f
        else (((p.x - xs[a]) * dx + (p.y - ys[a]) * dy) / lengthSq).coerceIn(0f, 1f)
        return hypot(p.x - (xs[a] + t * dx), p.y - (ys[a] + t * dy)) <= MIN_SPAN
    }
}
