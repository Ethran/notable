package com.ethran.notable.editor.utils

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
