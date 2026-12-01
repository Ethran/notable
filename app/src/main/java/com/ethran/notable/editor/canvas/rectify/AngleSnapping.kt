package com.ethran.notable.editor.canvas.rectify

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Rotates [b] about [a] onto the nearest axis, keeping its distance from [a] so the band's dirty
 * rect is unchanged by snapping. Returns [b] itself when no axis is within tolerance.
 */
internal fun snapBand(
    a: Point2D,
    b: Point2D,
    thresholds: RectifyThresholdsPx,
): Point2D {
    val guide = snapGuide(a, b, thresholds) ?: return b

    val dx = b.x - a.x
    val dy = b.y - a.y
    val length = sqrt(dx * dx + dy * dy)
    val angle = atan2(dy, dx)
    val deviation = wrapToPi(degreesToRadians(guide) - angle)

    val corrected = angle + deviation * thresholds.snapStrength
    return Point2D(
        x = a.x + cos(corrected) * length,
        y = a.y + sin(corrected) * length,
        pressure = b.pressure,
        tiltX = b.tiltX,
        tiltY = b.tiltY,
    )
}

/** The axis guide the line from [a] to [b] snaps to, in degrees in 0..359; null: none is near. */
internal fun snapGuide(a: Point2D, b: Point2D, thresholds: RectifyThresholdsPx): Int? {
    val step = thresholds.snapStepDeg
    if (!thresholds.snapEnabled || step <= 0) return null

    val dx = b.x - a.x
    val dy = b.y - a.y
    // No direction to snap, and normalising it would divide by zero.
    if (dx == 0f && dy == 0f) return null

    val angle = atan2(dy, dx)
    val guide = (angle / degreesToRadians(step)).roundToInt() * step
    val deviation = wrapToPi(degreesToRadians(guide) - angle)
    if (abs(deviation) > degreesToRadians(thresholds.snapToleranceDeg)) return null
    return guide.mod(360)
}

/** Wraps [angle] into (-pi, pi], so a miss from 350° to 10° measures 20° rather than 340°. */
private fun wrapToPi(angle: Float): Float {
    var wrapped = angle
    while (wrapped > PI) wrapped -= TWO_PI
    while (wrapped <= -PI) wrapped += TWO_PI
    return wrapped
}

internal fun degreesToRadians(degrees: Int): Float = degrees * PI / 180f

private const val PI = Math.PI.toFloat()
private const val TWO_PI = 2f * PI