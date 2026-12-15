package com.ethran.notable.editor.utils

import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.model.SimplePointF

/** Cuts closer than this (px) are treated as one. */
internal const val MIN_SPAN = 0.1f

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
    val crossings = lasso.crossings(points, cumulative)
    val spans = ArrayList<StrokeSpan>(crossings.size + 1)
    var from = 0f
    for (i in 0..crossings.size) {
        val to = if (i < crossings.size) crossings[i] else total
        if (i < crossings.size && (to - from < MIN_SPAN || total - to < MIN_SPAN)) continue
        val inside = lasso.encloses(points.pointAt((from + to) / 2, cumulative))
        val previous = spans.lastOrNull()
        if (previous?.inside == inside) spans[spans.lastIndex] = previous.copy(to = to)
        else spans.add(StrokeSpan(from, to, inside))
        from = to
    }
    return spans
}

/**
 * Whether [stroke] is wholly inside (true) or wholly outside (false) this lasso, from its stored
 * bounds and one point, without walking its path; null if an edge comes within its bounds.
 */
fun Lasso.sideOf(stroke: Stroke): Boolean? {
    if (stroke.points.isEmpty()) return false
    val nearEdge = touches(
        stroke.left - MIN_SPAN, stroke.top - MIN_SPAN,
        stroke.right + MIN_SPAN, stroke.bottom + MIN_SPAN
    )
    if (nearEdge) return null
    // No edge reaches the box, so every point in it is on the same side.
    return encloses(stroke.points[0])
}

/** Share of [stroke]'s length inside [lasso], 0..1. */
fun insideFraction(stroke: Stroke, lasso: Lasso): Float {
    val side = lasso.sideOf(stroke) ?: return insideFraction(splitByLasso(stroke.points, lasso))
    return if (side) 1f else 0f
}

/** Share of the stroke's length inside the lasso, 0..1; 0 or 1 for a dot. */
fun insideFraction(spans: List<StrokeSpan>): Float {
    val total = spans.sumOf { (it.to - it.from).toDouble() }
    if (total <= 0.0) return if (spans.any { it.inside }) 1f else 0f
    val inside = spans.sumOf { if (it.inside) (it.to - it.from).toDouble() else 0.0 }
    return (inside / total).toFloat()
}
