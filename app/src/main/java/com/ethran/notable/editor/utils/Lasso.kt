package com.ethran.notable.editor.utils

import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.StrokePoints
import com.ethran.notable.data.model.SimplePointF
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

    /** Whether the closed rectangle [left], [top], [right], [bottom] lies wholly inside the lasso without meeting its outline. */
    fun enclosesRect(left: Float, top: Float, right: Float, bottom: Float): Boolean =
        encloses(left, top) &&
            encloses(right, top) &&
            encloses(right, bottom) &&
            encloses(left, bottom) &&
            !intersectsRect(left, top, right, bottom)

    /** Whether any edge of the lasso meets the closed rectangle [left], [top], [right], [bottom]. */
    private fun intersectsRect(left: Float, top: Float, right: Float, bottom: Float): Boolean {
        forEachEdgeNear(left, top, right, bottom) { e ->
            if (edgeIntersectsRect(e, left, top, right, bottom)) return true
        }
        return false
    }

    // Liang-Barsky slab test of edge prev(e)->e against the closed rectangle [left..right] x [top..bottom].
    private fun edgeIntersectsRect(e: Int, left: Float, top: Float, right: Float, bottom: Float): Boolean {
        val c = prev(e)
        val x1 = xs[c]
        val y1 = ys[c]
        val dx = xs[e] - x1
        val dy = ys[e] - y1
        var tMin = 0f
        var tMax = 1f
        if (dx == 0f) {
            if (x1 < left || x1 > right) return false
        } else {
            val inv = 1f / dx
            val tx1 = (left - x1) * inv
            val tx2 = (right - x1) * inv
            tMin = max(tMin, min(tx1, tx2))
            tMax = min(tMax, max(tx1, tx2))
            if (tMin > tMax) return false
        }
        if (dy == 0f) {
            if (y1 < top || y1 > bottom) return false
        } else {
            val inv = 1f / dy
            val ty1 = (top - y1) * inv
            val ty2 = (bottom - y1) * inv
            tMin = max(tMin, min(ty1, ty2))
            tMax = min(tMax, max(ty1, ty2))
            if (tMin > tMax) return false
        }
        return tMin <= tMax
    }

    /** Lengths along the path where it crosses the lasso, sorted. */
    fun crossings(points: StrokePoints, cumulative: FloatArray): FloatArray {
        var count = 0
        for (i in 1 until points.size) {
            val aX = points.x(i - 1)
            val aY = points.y(i - 1)
            val bX = points.x(i)
            val bY = points.y(i)
            forEachEdgeNear(min(aX, bX), min(aY, bY), max(aX, bX), max(aY, bY)) { e ->
                val t = crossingFraction(aX, aY, bX, bY, prev(e), e) ?: return@forEachEdgeNear
                if (count == crossingBuffer.size) crossingBuffer = crossingBuffer.copyOf(count * 2)
                crossingBuffer[count++] = lerp(cumulative[i - 1], cumulative[i], t)
            }
        }
        return crossingBuffer.copyOf(count).apply { sort() }
    }

    /** Where segment ab meets edge cd, as a fraction of ab; null if they don't or are parallel. */
    private fun crossingFraction(aX: Float, aY: Float, bX: Float, bY: Float, c: Int, d: Int): Float? {
        val abX = bX - aX
        val abY = bY - aY
        val cdX = xs[d] - xs[c]
        val cdY = ys[d] - ys[c]
        val cross = abX * cdY - abY * cdX
        if (cross == 0f) return null
        val t = ((xs[c] - aX) * cdY - (ys[c] - aY) * cdX) / cross
        val u = ((xs[c] - aX) * abY - (ys[c] - aY) * abX) / cross
        return t.takeIf { t in 0f..1f && u in 0f..1f }
    }

    fun encloses(p: StrokePoint) = encloses(p.x, p.y)

    /** Non-zero winding test; a point on the outline is outside. */
    fun encloses(x: Float, y: Float): Boolean {
        if (n == 0) return false
        var winding = 0
        val band = band(y)
        for (i in bandStart[band] until bandStart[band + 1]) {
            val b = bandEdges[i]
            val a = prev(b)
            val side = (xs[b].toDouble() - xs[a]) * (y.toDouble() - ys[a]) -
                (x.toDouble() - xs[a]) * (ys[b].toDouble() - ys[a])
            if (side == 0.0 &&
                x >= min(xs[a], xs[b]) && x <= max(xs[a], xs[b]) &&
                y >= min(ys[a], ys[b]) && y <= max(ys[a], ys[b])
            ) return false
            if (ys[a] <= y && ys[b] > y && side > 0) winding++
            else if (ys[a] > y && ys[b] <= y && side < 0) winding--
        }
        return winding != 0
    }
}
