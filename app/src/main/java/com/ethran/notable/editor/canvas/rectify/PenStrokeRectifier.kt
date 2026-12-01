package com.ethran.notable.editor.canvas.rectify

import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.rawInputMaxPressure

/**
 * Turns a roughly straight pen gesture that pauses into a straight line, without help from the SDK or a panel: the
 * firmware's wobbly live track is replaced by a band from the pen-down point to the pen, and
 * [onPenUp] hands back a [RectifyCommit] for the adapter to draw.
 *
 * Time comes from [now] and the panel from [renderer], so a JVM test can drive a gesture point by
 * point. All state here belongs to exactly one gesture, and no SDK `TouchPoint` survives one.
 */
class PenStrokeRectifier(
    private val now: () -> Long,
    private val renderer: RectifyRenderer,
    private val thresholds: RectifyThresholdsPx,
    private val surfaceSize: () -> Pair<Int, Int> = { 0 to 0 },
    /** Told how straight the path was at each dwell, and whether that was straight enough. */
    private val onDwell: (PathStraightness, Boolean) -> Unit = { _, _ -> },
) {
    /** True between entering rectify and pen-up. */
    var isActive: Boolean = false
        private set

    /** A, the pen-down point. Kept because the SDK's own copy is recycled before pen-up. */
    private var pointA: Point2D? = null

    /** The pen's previous move, the reference the next dwell is measured from. */
    private var previousMove: Point2D? = null

    /** The way the pen came from A, which tells a line from writing. */
    private val path = StrokePath(thresholds.pathSpacingPx)

    /** The guides the line has been pulled off too often to snap to for now. */
    private val snapCooldown =
        SnapCooldown(now, thresholds.snapCooldownMs, thresholds.snapEscapesToMute)

    /** When the pen first came to rest; null while it is still travelling. */
    private var dwellStartedAt: Long? = null

    /** B, the latest move of the gesture, the line's far end at commit. */
    private var lastMove: Point2D? = null

    /** Where B was at the last push, reference for the move threshold. */
    private var lastBandDrawnAt: Point2D? = null

    /** When a move last pushed the band, reference for the interval throttle. */
    private var lastBandDrawTime = 0L

    /** When the band last reached the panel, whatever pushed it. */
    private var shownAt = 0L

    /**
     * The area of the band on the panel now, which the next push wipes. Null: none is. It is the
     * line's own area, not the area the adapter pushed: widening that by the adapter's margin on
     * every push grew it without end.
     */
    private var shownArea: RectBounds? = null

    private var gesturePageId: String = ""

    /** Taken once per gesture, so a toolbar change mid-stroke cannot split the band. */
    private var bandPaint: BandPaintSpec? = null

    /** The gesture's running mean pressure, raw as the SDK reported it. */
    private var pressureMean = 0f
    private var pressureSamples = 0

    /**
     * The pen went down at [a] on [pageId]. A null [a] means the SDK reported no position, so
     * nothing can be rectified: there is no A to start a line from.
     */
    fun onPenDown(
        a: Point2D?,
        pageId: String,
        pen: Pen,
        strokeWidthPx: Float,
        strokeWidth: Float,
        color: Int,
    ) {
        gesturePageId = pageId
        pointA = a
        path.reset(a)
        snapCooldown.reset()
        pressureMean = 0f
        pressureSamples = 0
        bandPaint = rectifyBandPaint(pen, color, strokeWidthPx, strokeWidth)
        a?.pressure?.let { foldPressure(it) }
        shownArea = null
        lastMove = null
        lastBandDrawnAt = null
        lastBandDrawTime = 0L
        shownAt = 0L
        clearDwellDetection()
    }

    /**
     * The pen moved to [b]. While rectifying this widens the band toward the pen, throttled;
     * otherwise it measures the dwell. [canRectify] is false in the modes whose pen draws no stroke.
     */
    fun onMove(b: Point2D, canRectify: Boolean) {
        // Folded for every move, so the travel before the dwell counts too.
        foldPressure(b.pressure)

        if (isActive) {
            // No A means no line to draw: hand the gesture back to the freehand path.
            val a = pointA ?: run {
                abandon()
                return
            }
            lastMove = b
            // Every move, pushed or not, and before anything asks where the line snaps.
            snapCooldown.onPenMove(snapGuide(a, b, thresholds))
            if (shouldPushBand(a, b)) {
                lastBandDrawTime = now()
                drawBand(a, b)
            }
            return
        }

        // The rest is part of the path too: small letters fit inside the dwell threshold.
        path.add(b)
        val previous = previousMove
        val a = pointA
        // The line's length so far is A to the pen, not A to the previous sample: measuring it
        // against the previous sample latches the gesture shut, because a stroke whose first sample
        // starts inside the floor could then never clear it — the early return below is what kept
        // previousMove from ever advancing.
        val longEnough = a != null && a.distanceTo(b) >= thresholds.distanceABThresholdPx

        if (previous != null && longEnough && b.distanceTo(previous) < thresholds.distanceThresholdPx) {
            val started = dwellStartedAt
            if (started == null) {
                dwellStartedAt = now()
                // previousMove stays put while a rest is being timed, so drifting out of the rest
                // breaks the dwell rather than re-timing it.
                return
            }
            if (!canRectify || now() - started <= thresholds.triggerTimeMs) return
            val straightness = path.straightnessTo(b)
            val straight = straightness.isStraight(thresholds)
            onDwell(straightness, straight)
            if (straight) {
                enterRectifyMode(a, b)
                return
            }
            // Writing. The dwell starts over below rather than closing the gesture: a hook at
            // pen-down followed by a long straight line is still a line.
        }

        previousMove = b
        dwellStartedAt = null
    }

    /**
     * The pen lifted at [upPoint]. Returns what to commit, or null when the gesture was not
     * rectifying and should be drawn freehand. The committed line is on the panel by then: the
     * throttle may have held its last moves back. The firmware's live drawing comes back after it.
     */
    fun onPenUp(upPoint: Point2D?): RectifyCommit? {
        if (!isActive) {
            clearDwellDetection()
            return null
        }
        isActive = false
        val a = pointA ?: run {
            renderer.rawDrawingRenderEnabled = true
            return null
        }
        val raw = lastMove ?: upPoint ?: a
        val b = snappedEnd(a, raw)
        if (lastBandDrawnAt?.distanceTo(b) != 0f) drawBand(a, raw)
        renderer.finishBand(sincePushMs = now() - shownAt)

        // The line's own area too, in case its push was refused.
        val line = bandPaint?.let { bandBounds(a, b, it.strokeWidthPx) }
        val dirty = listOfNotNull(shownArea, line).reduceOrNull(RectBounds::union)
        val pressure = pressureMean
        clearGestureState()
        return RectifyCommit(
            a = a,
            b = b,
            pageId = gesturePageId,
            dirty = dirty,
            pressure = pressure,
        )
    }

    /** Gives up on the gesture and wipes the band off the panel. */
    fun abandon() {
        if (!isActive) return
        isActive = false
        lastMove = null
        lastBandDrawnAt = null
        pointA = null
        bandPaint = null
        pressureMean = 0f
        pressureSamples = 0
        // Wiped first: the adapter refuses a push once the firmware renders again.
        renderer.wipeBand()
        renderer.rawDrawingRenderEnabled = true
        shownArea = null
    }

    /**
     * Disarms the dwell detector. It must not survive its gesture: a next stroke starting on the
     * previous stroke's last point would read as at rest from its very first move.
     */
    private fun clearDwellDetection() {
        previousMove = null
        dwellStartedAt = null
    }

    /** Drops everything belonging to the finished gesture, leaving the dwell detector clear. */
    private fun clearGestureState() {
        previousMove = null
        dwellStartedAt = null
        lastMove = null
        lastBandDrawnAt = null
        shownArea = null
        pointA = null
        bandPaint = null
        pressureMean = 0f
        pressureSamples = 0
    }

    private fun foldPressure(reading: Float) {
        pressureMean = foldBandPressure(
            mean = pressureMean,
            count = pressureSamples,
            reading = reading,
            maxPressure = rawInputMaxPressure,
        )
        if (reading > 0f) pressureSamples++
    }

    private fun enterRectifyMode(a: Point2D, b: Point2D) {
        // The dwell keeps firing while the pen rests; re-entering would clear the band area and
        // re-time the throttle, so every move would push a fresh EPD transaction.
        if (isActive) return

        isActive = true
        lastMove = b

        // Render off, input on: the heavier toggle would drop the rest of the gesture.
        renderer.rawDrawingRenderEnabled = false

        val (width, height) = surfaceSize()
        renderer.clearFirmwareLayer(RectBounds.ofSize(width, height))
        drawBand(a, b)
        // Nothing reached the panel, so there is no band to commit. Give up rather than let the
        // raw wobble through as a line.
        if (shownArea == null) {
            isActive = false
            renderer.rawDrawingRenderEnabled = true
        }
    }

    /** True once the pen has moved enough since the last push, and enough time has passed. */
    private fun shouldPushBand(a: Point2D, b: Point2D): Boolean {
        val reference = lastBandDrawnAt ?: a
        val moved = if (shownArea == null) Float.POSITIVE_INFINITY
        else snappedEnd(a, b).distanceTo(reference)
        return thresholds.push.isDue(moved, now() - lastBandDrawTime)
    }

    /** The axis guide the line to [b] is drawn on; null when none is near or it is muted. */
    private fun activeGuide(a: Point2D, b: Point2D): Int? =
        snapGuide(a, b, thresholds)?.takeUnless(snapCooldown::isMuted)

    /** [b] rotated onto an axis guide when one is active, as the panel shows it. */
    private fun snappedEnd(a: Point2D, b: Point2D): Point2D =
        if (activeGuide(a, b) == null) b else snapBand(a, b, thresholds)

    private fun drawBand(a: Point2D, b: Point2D) {
        val spec = (bandPaint ?: return).copy(pressure = pressureMean)
        val end = snappedEnd(a, b)
        val area = bandBounds(a, end, spec.strokeWidthPx) ?: return
        // The band shown before is in the area, so one push wipes it; what came before that is gone.
        val dirty = shownArea?.union(area) ?: area
        if (renderer.drawBand(a, end, spec, dirty)) {
            shownArea = area
            lastBandDrawnAt = end
            snapCooldown.onShown(activeGuide(a, b))
            shownAt = now()
        }
    }

    /** The screen area a band from [a] to [b] covers; null when none of it is on the screen. */
    private fun bandBounds(a: Point2D, b: Point2D, strokeWidth: Float): RectBounds? {
        val padding = (strokeWidth / 2f).toInt() + thresholds.bandPaddingPx
        val band = RectBounds(
            minOf(a.x, b.x).toInt() - padding,
            minOf(a.y, b.y).toInt() - padding,
            maxOf(a.x, b.x).toInt() + padding,
            maxOf(a.y, b.y).toInt() + padding,
        )
        val (width, height) = surfaceSize()
        return band.intersect(RectBounds.ofSize(width, height))
    }
}
