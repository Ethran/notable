package com.ethran.notable.editor.utils

import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.model.SimplePointF
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

private const val LASSO_SELECT_THRESHOLD = 0.5f

internal fun selectStrokesInLasso(
    strokes: List<Stroke>, points: List<SimplePointF>, mode: LassoMode
): List<Stroke> {
    val lasso = Lasso(points)
    return strokes.filter { stroke ->
        if (!lasso.overlaps(stroke)) return@filter false
        val fraction = insideFraction(stroke, lasso)
        when (mode) {
            LassoMode.TOUCH -> fraction > 0f
            LassoMode.INSIDE -> fraction >= LASSO_SELECT_THRESHOLD
        }
    }
}

/**
 * A closed lasso with edges grouped into horizontal bands. Query one stroke at a time
 * because queries reuse edge markers and a crossing buffer.
 */
class Lasso(points: List<SimplePointF>) {
    // Edge i runs from point i - 1 (wrapping) to point i.
    private val n = if (points.size < 3) 0 else points.size
    private val xs = FloatArray(n) { points[it].x }
    private val ys = FloatArray(n) { points[it].y }
    val left = xs.minOrNull() ?: 0f
    val top = ys.minOrNull() ?: 0f
    val right = xs.maxOrNull() ?: 0f
    val bottom = ys.maxOrNull() ?: 0f
    private val bandHeight = max((bottom - top) / max(n, 1), 1f)

    // Band b's edges are bandEdges[bandStart[b] until bandStart[b + 1]].
    private val bandStart = IntArray(n + 1)
    private val bandEdges: IntArray
    private val seen = IntArray(n)
    private var stamp = 0
    private var crossingBuffer = FloatArray(16)

    init {
        for (e in 0 until n) {
            val c = prev(e)
            for (band in band(min(ys[c], ys[e]))..band(max(ys[c], ys[e]))) bandStart[band + 1]++
        }
        for (b in 0 until n) bandStart[b + 1] += bandStart[b]
        bandEdges = IntArray(bandStart[n])
        val next = bandStart.copyOf(n)
        for (e in 0 until n) {
            val c = prev(e)
            for (band in band(min(ys[c], ys[e]))..band(max(ys[c], ys[e]))) bandEdges[next[band]++] = e
        }
    }

    /** Whether [stroke]'s stored bounds overlap the lasso's. */
    fun overlaps(stroke: Stroke) =
        stroke.left < right && left < stroke.right && stroke.top < bottom && top < stroke.bottom

    private fun prev(e: Int) = if (e == 0) n - 1 else e - 1

    private fun band(y: Float) = ((y - top) / bandHeight).toInt().coerceIn(0, n - 1)

    private inline fun forEachEdgeNear(
        left: Float, top: Float, right: Float, bottom: Float, action: (Int) -> Unit
    ) {
        if (n == 0) return
        stamp++
        for (band in band(top)..band(bottom)) for (i in bandStart[band] until bandStart[band + 1]) {
            val e = bandEdges[i]
            if (seen[e] == stamp) continue
            seen[e] = stamp
            val c = prev(e)
            if (max(xs[c], xs[e]) < left || min(xs[c], xs[e]) > right ||
                max(ys[c], ys[e]) < top || min(ys[c], ys[e]) > bottom
            ) continue
            action(e)
        }
    }

    /** Whether any edge comes within the box [left], [top], [right], [bottom]. */
    fun touches(left: Float, top: Float, right: Float, bottom: Float): Boolean {
        forEachEdgeNear(left, top, right, bottom) { return true }
        return false
    }

    /** Lengths along the path where it crosses the lasso, sorted. */
    fun crossings(points: List<StrokePoint>, cumulative: FloatArray): FloatArray {
        var count = 0
        for (i in 1 until points.size) {
            val a = points[i - 1]
            val b = points[i]
            forEachEdgeNear(min(a.x, b.x), min(a.y, b.y), max(a.x, b.x), max(a.y, b.y)) { e ->
                val t = crossingFraction(a, b, prev(e), e) ?: return@forEachEdgeNear
                if (count == crossingBuffer.size) crossingBuffer = crossingBuffer.copyOf(count * 2)
                crossingBuffer[count++] = lerp(cumulative[i - 1], cumulative[i], t)
            }
        }
        return crossingBuffer.copyOf(count).apply { sort() }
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
        val band = band(p.y)
        for (i in bandStart[band] until bandStart[band + 1]) {
            val b = bandEdges[i]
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
