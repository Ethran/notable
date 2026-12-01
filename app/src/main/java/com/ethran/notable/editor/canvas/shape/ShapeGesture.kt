package com.ethran.notable.editor.canvas.shape

import com.ethran.notable.editor.canvas.rectify.BandPaintSpec
import com.ethran.notable.editor.canvas.rectify.Point2D
import com.ethran.notable.editor.canvas.rectify.RectBounds
import com.ethran.notable.editor.canvas.rectify.foldBandPressure
import com.ethran.notable.editor.state.Shape
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.rawInputMaxPressure
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * A shape drawn by dragging from [a], where the pen went down, to [b], in screen pixels.
 * - Circle: [a] is the centre, the distance to [b] the radius.
 * - Rectangle: [a] and [b] are opposite corners, whichever way the pen went.
 */
data class DragShape(val shape: Shape, val a: Point2D, val b: Point2D, val spec: BandPaintSpec) {

    val radiusPx get() = a.distanceTo(b)

    val left get() = if (shape == Shape.CIRCLE) a.x - radiusPx else minOf(a.x, b.x)
    val top get() = if (shape == Shape.CIRCLE) a.y - radiusPx else minOf(a.y, b.y)
    val right get() = if (shape == Shape.CIRCLE) a.x + radiusPx else maxOf(a.x, b.x)
    val bottom get() = if (shape == Shape.CIRCLE) a.y + radiusPx else maxOf(a.y, b.y)

    /** What must reach [ShapeThresholds.minSizeMm]: the radius, or the shorter side. */
    val smallestPx: Float
        get() = when (shape) {
            Shape.CIRCLE -> radiusPx
            Shape.RECTANGLE -> minOf(abs(a.x - b.x), abs(a.y - b.y))
        }

    /** How far the outline moved since [other] of the same drag. */
    fun changeFrom(other: DragShape): Float = when (shape) {
        Shape.CIRCLE -> abs(radiusPx - other.radiusPx)
        Shape.RECTANGLE -> b.distanceTo(other.b)
    }
}

/**
 * What a finished gesture leaves behind.
 *
 * @param drawn the shape to draw; null when the gesture was too small to be one.
 * @param dirty the screen area to show again: the previews and the firmware's own ink are in it.
 */
data class ShapeCommit(val drawn: DragShape?, val pageId: String, val dirty: RectBounds)

/** What [ShapeGesture] needs from the panel. Called on the main thread, during the gesture. */
interface ShapeRenderer {
    /** The gesture starts: the app draws from here on, the firmware does not. */
    fun begin()

    /**
     * Shows the mark at [shape]'s start, and its outline if [outline], over [dirty], which also
     * covers what was shown before.
     */
    fun draw(shape: DragShape, outline: Boolean, dirty: RectBounds)
}

/** Distances in millimetres of panel, so they mean the same on every screen. */
data class ShapeThresholds(
    /** A shape smaller than this ([DragShape.smallestPx]) is not drawn. */
    val minSizeMm: Float = 1f,
    /** Change of the outline that makes another push worth it; each is one EPD transaction. */
    val minChangeMm: Float = 1f,
    /** Minimum gap between pushes. */
    val minIntervalMs: Long = 80,
    /** Half the length of the start mark's arms. */
    val markMm: Float = 1.5f,
    /** Slack around the shape, on top of its stroke. */
    val paddingMm: Float = 0.35f,
) {
    fun resolve(pxPerMm: Float) = ShapeThresholdsPx(
        minSizePx = minSizeMm * pxPerMm,
        minChangePx = minChangeMm * pxPerMm,
        minIntervalMs = minIntervalMs,
        markPx = markMm * pxPerMm,
        paddingPx = (paddingMm * pxPerMm).roundToInt(),
    )
}

/** [ShapeThresholds] in screen pixels. */
data class ShapeThresholdsPx(
    val minSizePx: Float,
    val minChangePx: Float,
    val minIntervalMs: Long,
    val markPx: Float,
    val paddingPx: Int,
)

/**
 * The Shape tool: pen down fixes one point of the shape, the pen drags the other, and the shape is
 * shown as it moves. Without the SDK or a panel, so a JVM test can drive it. State belongs to one
 * gesture.
 */
class ShapeGesture(
    private val now: () -> Long,
    private val renderer: ShapeRenderer,
    private val thresholds: ShapeThresholdsPx,
) {
    private var current: DragShape? = null
    private var pageId = ""
    private var shown: DragShape? = null
    private var shownAt = 0L

    /** Every outline the drag made, shown or not. The firmware's ink, if any, is inside it. */
    private var touched = RectBounds.EMPTY
    private var pressure = 0f
    private var pressureSamples = 0

    /** From pen-down until pen-up. */
    val isActive get() = current != null

    /** The pen went down at [at]; null (the SDK reported no position) starts nothing. */
    fun onPenDown(
        shape: Shape,
        at: Point2D?,
        pageId: String,
        pen: Pen,
        strokeWidthPx: Float,
        strokeWidth: Float,
        color: Int,
    ) {
        if (at == null) return
        this.pageId = pageId
        pressure = 0f
        pressureSamples = 0
        foldPressure(at.pressure)
        val start = DragShape(shape, at, at, shapePaint(pen, color, strokeWidthPx, strokeWidth))
        current = start
        shown = null
        touched = bounds(start)
        renderer.begin()
        show(start)
    }

    fun onMove(to: Point2D) {
        val before = current ?: return
        foldPressure(to.pressure)
        val next = before.copy(b = to, spec = before.spec.copy(pressure = pressure))
        current = next
        touched = touched.union(bounds(next))
        val changed = shown?.let { next.changeFrom(it) >= thresholds.minChangePx } ?: true
        if (changed && now() - shownAt >= thresholds.minIntervalMs) show(next)
    }

    /** The pen lifted. Returns what to commit; null if no gesture was under way. */
    fun onPenUp(): ShapeCommit? {
        val last = current ?: return null
        current = null
        return ShapeCommit(drawn = last.takeIf(::isLargeEnough), pageId = pageId, dirty = touched)
    }

    /** Gives the gesture up. Returns the area to show again; null if none was under way. */
    fun abandon(): RectBounds? = onPenUp()?.dirty

    private fun show(shape: DragShape) {
        val area = bounds(shape)
        val dirty = shown?.let { area.union(bounds(it)) } ?: area
        renderer.draw(shape, outline = isLargeEnough(shape), dirty = dirty)
        shown = shape
        shownAt = now()
    }

    private fun isLargeEnough(shape: DragShape) = shape.smallestPx >= thresholds.minSizePx

    /** The screen area of [shape], its stroke and its start mark. */
    private fun bounds(shape: DragShape): RectBounds {
        val stroke = shape.spec.strokeWidthPx
        val mark = thresholds.markPx
        return RectBounds(
            floor(minOf(shape.left - stroke, shape.a.x - mark)).toInt(),
            floor(minOf(shape.top - stroke, shape.a.y - mark)).toInt(),
            ceil(maxOf(shape.right + stroke, shape.a.x + mark)).toInt(),
            ceil(maxOf(shape.bottom + stroke, shape.a.y + mark)).toInt(),
        ).inflate(thresholds.paddingPx)
    }

    private fun foldPressure(reading: Float) {
        pressure = foldBandPressure(pressure, pressureSamples, reading, rawInputMaxPressure)
        if (reading > 0f) pressureSamples++
    }
}

/**
 * Pens whose shape is a plain even line; the others are painted by their own renderer. Calligraphy
 * is not here, unlike for a rectified line: its width changes with the outline's direction.
 */
private val flatShapePens =
    setOf(Pen.BALLPEN, Pen.REDBALLPEN, Pen.GREENBALLPEN, Pen.BLUEBALLPEN, Pen.MARKER)

internal fun shapePaint(pen: Pen, color: Int, strokeWidthPx: Float, strokeWidth: Float) =
    BandPaintSpec(
        pen = pen,
        strokeWidthPx = strokeWidthPx,
        strokeWidth = strokeWidth,
        color = color,
        darken = pen == Pen.MARKER,
        stamped = pen !in flatShapePens,
    )
