package com.ethran.notable.editor.canvas.rectify

import kotlin.math.abs

/**
 * How far a path strays from the straight line between its ends, in pixels. Two measures, because
 * each alone lets some handwriting through: a long cursive word stays close to its line but is far
 * longer than it, and a shallow arc is barely longer than its line but bows away from it.
 */
data class PathStraightness(
    /** Distance between the path's ends. */
    val chordPx: Float,
    /** Length of the path actually travelled. */
    val lengthPx: Float,
    /** The farthest the path gets from the line through its ends. */
    val deviationPx: Float,
) {

    /** True when the path reads as an attempt at a straight line rather than as writing. */
    fun isStraight(thresholds: RectifyThresholdsPx): Boolean {
        val allowedDeviation = (chordPx * thresholds.straightDeviationRatio)
            .coerceAtMost(thresholds.straightDeviationMaxPx)
            // Last, so a short line keeps its floor.
            .coerceAtLeast(thresholds.straightDeviationMinPx)
        val allowedLength =
            chordPx * thresholds.straightLengthRatio + thresholds.straightLengthSlackPx
        return deviationPx <= allowedDeviation && lengthPx <= allowedLength
    }
}

/**
 * The path of one gesture, kept as points at least [spacingPx] apart: a digitizer's jitter around a
 * resting pen would otherwise add up to length the pen never travelled.
 */
internal class StrokePath(private val spacingPx: Float) {

    private val points = ArrayList<Point2D>()

    /** Starts a new path at [start]; null leaves it empty. */
    fun reset(start: Point2D?) {
        points.clear()
        start?.let { points.add(it) }
    }

    fun add(point: Point2D) {
        val last = points.lastOrNull()
        if (last == null || last.distanceTo(point) >= spacingPx) points.add(point)
    }

    /** The path so far, judged against the line from its start to [end]. */
    fun straightnessTo(end: Point2D): PathStraightness {
        val start = points.firstOrNull() ?: return PathStraightness(0f, 0f, 0f)
        val dx = end.x - start.x
        val dy = end.y - start.y
        val chord = start.distanceTo(end)

        var length = 0f
        var deviation = 0f
        var previous = start
        for (point in points) {
            length += previous.distanceTo(point)
            previous = point
            val off = if (chord > 0f) {
                abs(dx * (point.y - start.y) - dy * (point.x - start.x)) / chord
            } else {
                start.distanceTo(point)
            }
            deviation = maxOf(deviation, off)
        }
        length += previous.distanceTo(end)
        return PathStraightness(chordPx = chord, lengthPx = length, deviationPx = deviation)
    }
}
