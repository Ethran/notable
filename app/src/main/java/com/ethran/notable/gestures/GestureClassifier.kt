package com.ethran.notable.gestures

import io.shipbook.shipbooksdk.ShipBook
import kotlin.math.abs
import kotlin.math.pow

private val log = ShipBook.getLogger("GestureClassifier")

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

/** The settings that affect *recognition* (not which action a gesture maps to). */
data class GestureFlags(
    val smoothScroll: Boolean,
)

/**
 * End-of-gesture classification: pure function from what the fingers did to
 * the [GestureEvent]s it means. Reads no settings besides [flags] and calls
 * only pure [PointerTracker] members, so it can be exercised in JVM tests
 * with synthetic input sequences.
 */
fun classifyGesture(
    tracker: PointerTracker,
    mode: GestureMode,
    flags: GestureFlags,
    thresholds: GestureThresholds,
): List<GestureEvent> {
    val events = mutableListOf<GestureEvent>()
    val fingers = tracker.maxConcurrentPressed

    log.d("classifyGesture: fingers=$fingers mode=$mode")

    if (fingers == 1) {
        if (isOneFingerTap(tracker, thresholds)) events += GestureEvent.Tap(fingers = 1)
    } else if (fingers == 2) {
        if (isTwoFingerTap(tracker, mode, thresholds)) events += GestureEvent.Tap(fingers = 2)
    } else if (fingers == 3) {
        if (isThreeFingerTap(tracker, mode, thresholds)) {
            events += GestureEvent.Tap(fingers = 3)
        }
    }

    if (mode == GestureMode.Normal) {
        // Multi-finger swipes use the accumulated centroid travel (survives
        // fingers re-landing mid-swipe) and a shorter distance threshold;
        // one-finger swipes keep the per-track measure.
        val horizontalDrag: Float
        val swipeThresholdPx: Float
        if (fingers == 1) {
            horizontalDrag = tracker.horizontalDrag(thresholds.swipeNoiseFloorPx)
            swipeThresholdPx = thresholds.swipePx
        } else {
            val net = tracker.netCentroidTravel()
            horizontalDrag = if (abs(net.x) > abs(net.y)) net.x else 0f
            swipeThresholdPx = thresholds.multiFingerSwipePx
        }
        if (horizontalDrag < -swipeThresholdPx) {
            events += GestureEvent.Swipe(fingers, GestureEvent.Direction.Left)
        } else if (horizontalDrag > swipeThresholdPx) {
            events += GestureEvent.Swipe(fingers, GestureEvent.Direction.Right)
        }
    }

    if (!flags.smoothScroll && fingers == 1) {
        val verticalDrag = tracker.verticalDrag(thresholds.swipeNoiseFloorPx)
        if (abs(verticalDrag) > thresholds.swipePx) {
            events += GestureEvent.VerticalScroll(verticalDrag)
        }
    }

    return events
}

// --- Classification predicates: thresholds applied to tracker geometry. ---

fun isOneFingerTap(tracker: PointerTracker, thresholds: GestureThresholds): Boolean {
    return tracker.totalTravel() < thresholds.tapMovementTolerancePx &&
            tracker.inputDuration() < ONE_FINGER_TOUCH_TAP_TIME
}

fun isTwoFingerTap(
    tracker: PointerTracker,
    mode: GestureMode,
    thresholds: GestureThresholds,
): Boolean {
    if (tracker.maxConcurrentPressed == 1) return false
    if (mode != GestureMode.Normal) return false
    // A short, quick pinch can be within the tap's travel and time; it is not a tap.
    if (abs(tracker.pinchRatio()) > PINCH_ZOOM_THRESHOLD) return false
    val duration = tracker.inputDuration()
    val fingers = tracker.maxConcurrentPressed
    val travel = tracker.totalTravel()
    log.v(
        "2-finger tap check: " +
                "fingers=$fingers, " +
                "mode=$mode, " +
                "duration=$duration, " +
                "travel=$travel, " +
                "travelThreshold=${thresholds.twoFingerTapMovementTolerancePx}, " +
                "minTime=$TWO_FINGER_TOUCH_TAP_MIN_TIME, " +
                "maxTime=$TWO_FINGER_TOUCH_TAP_MAX_TIME"
    )


    return travel < thresholds.twoFingerTapMovementTolerancePx &&
            duration < TWO_FINGER_TOUCH_TAP_MAX_TIME &&
            duration > TWO_FINGER_TOUCH_TAP_MIN_TIME
}

fun isThreeFingerTap(
    tracker: PointerTracker,
    mode: GestureMode,
    thresholds: GestureThresholds,
): Boolean {
    // Same guard as [isTwoFingerTap]: a modal gesture (hold, scroll, pan/pinch)
    // is closed out by `finishModalGesture` before anything is classified, so
    // this cannot fire today — it pins the invariant on the predicate itself,
    // for any caller that classifies without that pump in front of it.
    if (mode != GestureMode.Normal) return false

    val fingers = tracker.maxConcurrentPressed
    val duration = tracker.inputDuration()
    val travel = tracker.totalTravel()
    log.v(
        "3-finger tap check: " +
                "fingers=$fingers, " +
                "mode=$mode, " +
                "duration=$duration, " +
                "travel=$travel, " +
                "travelThreshold=${thresholds.twoFingerTapMovementTolerancePx}, " +
                "minTime=$TWO_FINGER_TOUCH_TAP_MIN_TIME, " +
                "maxTime=$TWO_FINGER_TOUCH_TAP_MAX_TIME"
    )

    return  travel < thresholds.twoFingerTapMovementTolerancePx &&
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
    return mode == GestureMode.Normal &&
            tracker.maxConcurrentPressed == 1 &&
            abs(tracker.verticalDrag(thresholds.swipeNoiseFloorPx)) > thresholds.smoothScrollEnterPx
}
