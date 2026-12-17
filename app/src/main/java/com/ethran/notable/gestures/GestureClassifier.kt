package com.ethran.notable.gestures

import kotlin.math.abs
import kotlin.math.pow

/**
 * Recognizer phase of the gesture in progress. Owned by the receiver;
 * transitions carry EPD refresh-mode side effects and are applied in one
 * place (`applyGestureMode`).
 */
enum class GestureMode(
    /** The page moves: the pen stays off from the start until it has settled. */
    val movesPage: Boolean = false,
) {
    Selection,
    Scroll(movesPage = true),

    /** Two fingers panning and pinch-zooming together — one continuous transform. */
    Transform(movesPage = true),
    Normal,
}

/**
 * End-of-gesture classification of a gesture that ended in Normal mode: pure
 * function from what the fingers did to the [GestureEvent] it means, a tap or
 * a swipe, or null. Reads no settings and calls only pure [PointerTracker]
 * members, so it can be exercised in JVM tests with synthetic input sequences.
 */
fun classifyGesture(tracker: PointerTracker, thresholds: GestureThresholds): GestureEvent? {
    val fingers = tracker.maxConcurrentPressed
    val tapped = when (fingers) {
        1 -> isOneFingerTap(tracker, thresholds)
        2 -> isTwoFingerTap(tracker, thresholds)
        3 -> isThreeFingerTap(tracker, thresholds)
        else -> false
    }
    return if (tapped) GestureEvent.Tap(fingers) else swipeOf(tracker, fingers, thresholds)
}

/**
 * A horizontal swipe of [fingers]: a travel more horizontal than vertical, past the threshold.
 * Multi-finger swipes use the accumulated centroid travel (survives fingers re-landing mid-swipe)
 * and a shorter distance threshold.
 */
private fun swipeOf(tracker: PointerTracker, fingers: Int, thresholds: GestureThresholds): GestureEvent.Swipe? {
    val travel = if (fingers == 1) tracker.singleFingerDrag() else tracker.netCentroidTravel()
    val thresholdPx = if (fingers == 1) thresholds.swipePx else thresholds.multiFingerSwipePx
    val horizontal = if (abs(travel.x) > abs(travel.y)) travel.x else 0f
    return when {
        horizontal < -thresholdPx -> GestureEvent.Swipe(fingers, GestureEvent.Direction.Left)
        horizontal > thresholdPx -> GestureEvent.Swipe(fingers, GestureEvent.Direction.Right)
        else -> null
    }
}

// --- Classification predicates: thresholds applied to tracker geometry. ---

private fun isOneFingerTap(tracker: PointerTracker, thresholds: GestureThresholds): Boolean {
    return tracker.totalTravel() < thresholds.tapMovementTolerancePx &&
            tracker.inputDuration() < ONE_FINGER_TOUCH_TAP_TIME
}

private fun isTwoFingerTap(tracker: PointerTracker, thresholds: GestureThresholds): Boolean {
    // A short, quick pinch can be within the tap's travel and time; it is not a tap.
    if (abs(tracker.pinchRatio()) > PINCH_ZOOM_THRESHOLD) return false
    val duration = tracker.inputDuration()
    return tracker.totalTravel() < thresholds.twoFingerTapMovementTolerancePx &&
            duration < TWO_FINGER_TOUCH_TAP_MAX_TIME &&
            duration > TWO_FINGER_TOUCH_TAP_MIN_TIME
}

/** Three fingers held still briefly; travelling, they are left to the QuickNav swipe-up. */
private fun isThreeFingerTap(tracker: PointerTracker, thresholds: GestureThresholds): Boolean {
    val duration = tracker.inputDuration()
    return tracker.totalTravel() < thresholds.twoFingerTapMovementTolerancePx &&
            duration < TWO_FINGER_TOUCH_TAP_MAX_TIME &&
            duration > TWO_FINGER_TOUCH_TAP_MIN_TIME
}

/**
 * Three or more fingers swiping up — the app-level gesture that opens
 * QuickNav. Measured on the accumulated centroid travel so a finger dropping
 * and re-landing mid-swipe doesn't under-measure it; the direction check
 * keeps it clear of the horizontal three-finger swipe actions.
 */
fun isQuickNavSwipe(tracker: PointerTracker, thresholds: GestureThresholds): Boolean {
    if (tracker.maxConcurrentPressed < QUICK_NAV_FINGER_COUNT) return false
    val net = tracker.netCentroidTravel()
    // Screen coordinates: up is negative y.
    return net.y < -thresholds.multiFingerSwipePx && abs(net.y) > abs(net.x)
}

/**
 * Hold detection measures against "now" — a stationary finger sends no events. Only before the
 * gesture has a mode: the travel is measured from where the finger landed, so a scroll that comes
 * back past its start would look held.
 */
fun isHoldingOneFinger(tracker: PointerTracker, mode: GestureMode, thresholds: GestureThresholds): Boolean {
    return mode == GestureMode.Normal &&
            tracker.elapsedSinceStart() >= HOLD_THRESHOLD_MS &&
            tracker.maxConcurrentPressed == 1 &&
            tracker.totalTravel() < thresholds.tapMovementTolerancePx
}

/**
 * Whether the two fingers pinch, not just drag: since both were down, their distance changed past
 * the pinch slop, and by more than they moved together. A drag's fingers drift apart or together
 * a little over its whole length; a pinch changes their distance more than it moves them.
 */
fun isPinching(tracker: PointerTracker, thresholds: GestureThresholds): Boolean {
    val spread = abs(tracker.liveSpreadChange())
    return spread > thresholds.pinchSlopPx && spread > tracker.liveCenterTravel()
}

/** How much the zoom grows when the fingers' distance grows by [spread] ([ZOOM_RESPONSE]). */
fun zoomForSpread(spread: Float): Float = spread.pow(ZOOM_RESPONSE)

/**
 * Two-finger transform (pan + pinch-zoom as one gesture). Enters on a pan
 * ([GestureThresholds.panEnterPx]) or, with [pinchZoom] on, on a pinch
 * ([PINCH_ZOOM_THRESHOLD]). With it off a pinch does nothing.
 */
fun shouldEnterTransform(
    tracker: PointerTracker,
    mode: GestureMode,
    thresholds: GestureThresholds,
    pinchZoom: Boolean,
): Boolean {
    if (mode != GestureMode.Normal) return false
    if (tracker.maxConcurrentPressed != 2 || tracker.pressedCount() != 2) return false
    val panning = tracker.centroidTravel() > thresholds.panEnterPx
    val pinching = pinchZoom && abs(tracker.pinchRatio()) > PINCH_ZOOM_THRESHOLD
    return panning || pinching
}

fun shouldEnterScroll(
    tracker: PointerTracker,
    mode: GestureMode,
    thresholds: GestureThresholds,
): Boolean {
    if (mode != GestureMode.Normal || tracker.maxConcurrentPressed != 1) return false
    val drag = tracker.singleFingerDrag()
    return abs(drag.y) > abs(drag.x) && abs(drag.y) > thresholds.scrollEnterPx
}
