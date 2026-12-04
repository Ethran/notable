package com.ethran.notable.editor.canvas

import com.ethran.notable.data.model.SimplePointF
import kotlin.math.hypot

/**
 * A lasso stroke the pen stops and holds on, far enough from where it started: it selects what is
 * below it instead of what it encloses. Screen coordinates.
 */
class SelectBelowGesture(
    private val now: () -> Long,
    private val restRadiusPx: Float,
    private val minTravelPx: Float,
    val holdMs: Long = 600,
) {
    /** The stroke so far. */
    val path = mutableListOf<SimplePointF>()

    /** The hold was reached: the rest of this stroke is not a lasso. */
    var triggered = false
        private set

    private var rest: SimplePointF? = null
    private var restSince = 0L

    fun onPenDown(x: Float, y: Float) {
        reset()
        onMove(x, y)
    }

    /** Returns true when the pen came to a new resting place: the hold is timed from now. */
    fun onMove(x: Float, y: Float): Boolean {
        if (triggered) return false
        val point = SimplePointF(x, y)
        path += point
        val previous = rest
        if (previous != null && hypot(x - previous.x, y - previous.y) <= restRadiusPx) return false
        rest = point
        restSince = now()
        return true
    }

    /** Whether the pen has held long enough; if so, the gesture is triggered. */
    fun trigger(): Boolean {
        val resting = rest ?: return false
        if (triggered || now() - restSince < holdMs) return false
        val start = path.first()
        if (hypot(resting.x - start.x, resting.y - start.y) < minTravelPx) return false
        triggered = true
        return true
    }

    fun reset() {
        path.clear()
        triggered = false
        rest = null
    }
}
