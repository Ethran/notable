package com.ethran.notable.editor.utils

import com.ethran.notable.data.db.Stroke

/** Whether the stroke's path enters the rectangle, not just its bounding box. */
fun strokeTouchesRect(stroke: Stroke, left: Float, top: Float, right: Float, bottom: Float): Boolean {
    if (stroke.right < left || stroke.left > right || stroke.bottom < top || stroke.top > bottom) return false
    val points = stroke.points
    if (points.size == 1) {
        val p = points[0]
        return p.x in left..right && p.y in top..bottom
    }
    for (i in 1 until points.size) {
        if (segmentTouchesRect(points.x(i - 1), points.y(i - 1), points.x(i), points.y(i), left, top, right, bottom)) {
            return true
        }
    }
    return false
}

// Liang–Barsky clipping.
private fun segmentTouchesRect(
    x0: Float, y0: Float, x1: Float, y1: Float,
    left: Float, top: Float, right: Float, bottom: Float,
): Boolean {
    var lo = 0f
    var hi = 1f
    fun clip(p: Float, q: Float): Boolean {
        if (p == 0f) return q >= 0f
        val u = q / p
        if (p < 0f) {
            if (u > hi) return false
            if (u > lo) lo = u
        } else {
            if (u < lo) return false
            if (u < hi) hi = u
        }
        return true
    }
    val dx = x1 - x0
    val dy = y1 - y0
    return clip(-dx, x0 - left) && clip(dx, right - x0) && clip(-dy, y0 - top) && clip(dy, bottom - y0)
}
