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
    private var xs = FloatArray(INITIAL_CAPACITY)
    private var ys = FloatArray(INITIAL_CAPACITY)
    private var size = 0

    /** The stroke so far. */
    fun path(): List<SimplePointF> = List(size) { SimplePointF(xs[it], ys[it]) }

    /** The hold was reached: the rest of this stroke is not a lasso. */
    var triggered = false
        private set

    private var restX = 0f
    private var restY = 0f
    private var restSince = 0L

    fun onPenDown(x: Float, y: Float) {
        reset()
        onMove(x, y)
    }

    fun onMove(x: Float, y: Float) {
        if (triggered) return
        if (size == xs.size) {
            xs = xs.copyOf(size * 2)
            ys = ys.copyOf(size * 2)
        }
        xs[size] = x
        ys[size] = y
        size++
        if (size > 1 && hypot(x - restX, y - restY) <= restRadiusPx) return
        restX = x
        restY = y
        restSince = now()
    }

    /** Milliseconds until the pen has rested long enough where it is; zero or less once it has. */
    fun untilHold(): Long = restSince + holdMs - now()

    /** Whether the pen has held long enough; if so, the gesture is triggered. */
    fun trigger(): Boolean {
        if (size == 0 || triggered || untilHold() > 0) return false
        if (hypot(restX - xs[0], restY - ys[0]) < minTravelPx) return false
        triggered = true
        return true
    }

    fun reset() {
        size = 0
        triggered = false
    }

    private companion object {
        const val INITIAL_CAPACITY = 512
    }
}
