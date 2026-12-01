package com.ethran.notable.editor.canvas.shape

import com.ethran.notable.editor.canvas.rectify.BandPaintSpec
import com.ethran.notable.editor.canvas.rectify.Point2D
import com.ethran.notable.editor.canvas.rectify.RectBounds
import com.ethran.notable.editor.canvas.rectify.foldBandPressure
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.rawInputMaxPressure
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/** A circle in screen pixels, and how it is painted. */
data class Circle(val center: Point2D, val radiusPx: Float, val spec: BandPaintSpec)

/**
 * What a finished gesture leaves behind.
 *
 * @param circle the circle to draw; null when the gesture was too small to be one.
 * @param dirty the screen area to show again: the previews and the firmware's own ink are in it.
 */
data class CircleCommit(val circle: Circle?, val pageId: String, val dirty: RectBounds)

/** What [CircleGesture] needs from the panel. Called on the main thread, during the gesture. */
interface CircleRenderer {
    /** The gesture starts: the app draws from here on, the firmware does not. */
    fun begin()

    /** Shows [circle] and its centre over [dirty], which also covers what was shown before. */
    fun draw(circle: Circle, dirty: RectBounds)
}

/** Distances in millimetres of panel, so they mean the same on every screen. */
data class CircleThresholds(
    /** A smaller radius is a tap, not a circle. */
    val minRadiusMm: Float = 1f,
    /** Radius change that makes another push worth it; each is one EPD transaction. */
    val minChangeMm: Float = 1f,
    /** Minimum gap between pushes. */
    val minIntervalMs: Long = 80,
    /** Half the length of the centre mark's arms. */
    val centerMarkMm: Float = 1.5f,
    /** Slack around the circle, on top of its stroke. */
    val paddingMm: Float = 0.35f,
) {
    fun resolve(pxPerMm: Float) = CircleThresholdsPx(
        minRadiusPx = minRadiusMm * pxPerMm,
        minChangePx = minChangeMm * pxPerMm,
        minIntervalMs = minIntervalMs,
        centerMarkPx = centerMarkMm * pxPerMm,
        paddingPx = (paddingMm * pxPerMm).roundToInt(),
    )
}

/** [CircleThresholds] in screen pixels. */
data class CircleThresholdsPx(
    val minRadiusPx: Float,
    val minChangePx: Float,
    val minIntervalMs: Long,
    val centerMarkPx: Float,
    val paddingPx: Int,
)

/**
 * The circle tool: pen down sets the centre, the distance to the pen the radius, shown as the pen
 * moves. Without the SDK or a panel, so a JVM test can drive it. State belongs to one gesture.
 */
class CircleGesture(
    private val now: () -> Long,
    private val renderer: CircleRenderer,
    private val thresholds: CircleThresholdsPx,
) {
    private var center: Point2D? = null
    private var spec: BandPaintSpec? = null
    private var pageId = ""
    private var radius = 0f

    /** The largest radius reached: every pen position, so all firmware ink, is inside it. */
    private var maxRadius = 0f
    private var shownRadius = 0f
    private var shownAt = 0L
    private var pressure = 0f
    private var pressureSamples = 0

    /** From pen-down until pen-up. */
    val isActive get() = center != null

    /** The pen went down at [at]; null (the SDK reported no position) starts nothing. */
    fun onPenDown(
        at: Point2D?,
        pageId: String,
        pen: Pen,
        strokeWidthPx: Float,
        strokeWidth: Float,
        color: Int,
    ) {
        if (at == null) return
        center = at
        this.pageId = pageId
        radius = 0f
        maxRadius = 0f
        shownRadius = 0f
        pressure = 0f
        pressureSamples = 0
        foldPressure(at.pressure)
        spec = circlePaint(pen, color, strokeWidthPx, strokeWidth)
        renderer.begin()
        show()
    }

    fun onMove(to: Point2D) {
        val center = center ?: return
        foldPressure(to.pressure)
        radius = center.distanceTo(to)
        maxRadius = maxOf(maxRadius, radius)
        val changed = abs(radius - shownRadius) >= thresholds.minChangePx
        if (changed && now() - shownAt >= thresholds.minIntervalMs) show()
    }

    /** The pen lifted. Returns what to commit; null if no gesture was under way. */
    fun onPenUp(): CircleCommit? {
        val circle = current() ?: return null
        val commit = CircleCommit(
            circle = circle.takeIf { radius >= thresholds.minRadiusPx },
            pageId = pageId,
            dirty = bounds(circle, maxRadius),
        )
        center = null
        return commit
    }

    /** Gives the gesture up. Returns the area to show again; null if none was under way. */
    fun abandon(): RectBounds? = onPenUp()?.dirty

    private fun show() {
        val circle = current() ?: return
        // Concentric, so the larger of the two covers both the old preview and the new one.
        val dirty = bounds(circle, maxOf(radius, shownRadius))
        renderer.draw(circle, dirty)
        shownRadius = radius
        shownAt = now()
    }

    private fun current(): Circle? {
        val center = center ?: return null
        val spec = spec ?: return null
        return Circle(center, radius, spec.copy(pressure = pressure))
    }

    private fun bounds(circle: Circle, radius: Float): RectBounds {
        val reach = maxOf(radius + circle.spec.strokeWidthPx, thresholds.centerMarkPx)
        val r = ceil(reach).toInt() + thresholds.paddingPx
        val x = circle.center.x.roundToInt()
        val y = circle.center.y.roundToInt()
        return RectBounds(x - r, y - r, x + r, y + r)
    }

    private fun foldPressure(reading: Float) {
        pressure = foldBandPressure(pressure, pressureSamples, reading, rawInputMaxPressure)
        if (reading > 0f) pressureSamples++
    }
}

/**
 * Pens whose circle is a plain even line; the others are painted by their own renderer. Calligraphy
 * is not here, unlike for a rectified line: its width changes all the way around a circle.
 */
private val flatCirclePens =
    setOf(Pen.BALLPEN, Pen.REDBALLPEN, Pen.GREENBALLPEN, Pen.BLUEBALLPEN, Pen.MARKER)

internal fun circlePaint(pen: Pen, color: Int, strokeWidthPx: Float, strokeWidth: Float) =
    BandPaintSpec(
        pen = pen,
        strokeWidthPx = strokeWidthPx,
        strokeWidth = strokeWidth,
        color = color,
        darken = pen == Pen.MARKER,
        stamped = pen !in flatCirclePens,
    )
