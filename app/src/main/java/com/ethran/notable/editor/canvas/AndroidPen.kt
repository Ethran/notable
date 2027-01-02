package com.ethran.notable.editor.canvas

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.toRect
import androidx.core.graphics.withSave
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.drawing.PenInk
import com.ethran.notable.editor.drawing.StrokeRenderers
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.ui.toolbar.TOOLBAR_HEIGHT
import com.ethran.notable.editor.utils.DT_MAX_VALUE_MS
import com.ethran.notable.editor.utils.ERASER_SWATH_WIDTH
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.calculateBoundingBox
import com.ethran.notable.editor.utils.createStroke
import com.ethran.notable.editor.utils.rawDrawingArea
import com.ethran.notable.ui.convertDpToPixel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.time.Duration.Companion.milliseconds

private const val MAX_GAP_PX = 4f

// From posting the page until the screen shows it: a few frames.
private val PAGE_SHOWN_AFTER = 80.milliseconds

/**
 * PROTOTYPE. The pen of a device without an Onyx pen: reads Android's events, shows the live ink and
 * hands each finished track to [StrokeCommitter]. Main thread.
 */
class AndroidPen(
    private val view: DrawCanvas,
    private val page: PageView,
    private val viewModel: EditorViewModel,
    private val committer: StrokeCommitter,
    private val scope: CoroutineScope,
) {
    /** Shows the exact preview. Goes on top of [view] and [fastInk]: each of their surfaces is a hole in the window. */
    val exactInk: View = object : View(view.context) {
        override fun onDraw(canvas: Canvas) = this@AndroidPen.draw(canvas)
    }

    /** The layer for the fast preview; null until [com.ethran.notable.editor.ui.EditorSurface] adds it. */
    var fastInk: FastInkView? = null

    /** A stroke, from touch until its live ink is taken away. */
    private class Active(
        val pointerId: Int,
        val finger: Boolean,
        val erases: Boolean,
        val startTime: Long,
        val showing: Long,
        val viewport: PageViewport,
        val limit: Rect,
        /** Null while [StrokeRenderers] draws the live ink. */
        val ink: PenInk?,
        val fast: Boolean,
    ) {
        val points = ArrayList<StrokePoint>() // on the screen
        var outside = false
        var lastTime = startTime
        var bounds = Rect()
        var posted = false
    }

    private val exactAge = InkAge("exact preview")
    private var active: Active? = null

    // Finished, but maybe not visible on the page yet: their live ink stays, or they would blink.
    private val lifted = mutableListOf<Active>()
    private val sample = MotionEvent.PointerCoords()
    private val toolbarState get() = viewModel.toolbarState.value

    /** Takes [event] of a pen or, for trying this without one, of a [finger]. Returns whether it writes. */
    fun onTouch(event: MotionEvent, finger: Boolean = false): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancel() // a stroke whose end never came
                begin(event, finger)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (active?.finger == true) cancel()
                begin(event, finger = false)
            }
            MotionEvent.ACTION_MOVE -> add(event)
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val track = active ?: return false
                if (event.getPointerId(event.actionIndex) != track.pointerId) return true // a palm
                if (event.flags and MotionEvent.FLAG_CANCELED != 0) cancel() else finish(event)
                return true
            }
            MotionEvent.ACTION_CANCEL -> cancel()
        }
        return active != null
    }

    private fun begin(event: MotionEvent, finger: Boolean) {
        val index = event.actionIndex
        val tool = event.getToolType(index)
        val isPen = tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER
        if (active != null || !isPen && !finger || !view.canWrite) return
        val erases = tool == MotionEvent.TOOL_TYPE_ERASER || event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0
        val toolbarHeight = if (toolbarState.isToolbarOpen) convertDpToPixel(TOOLBAR_HEIGHT, view.context).toInt() else 0
        val viewport = page.viewport.value
        // Only the fountain pen has shapes for it. All others show the exact preview.
        val fast = GlobalAppSettings.current.fastPenPreview && fastInk != null &&
            (toolbarState.pen == Pen.FOUNTAIN || erases || toolbarState.mode == Mode.Erase || toolbarState.mode == Mode.Select)
        active = Active(
            pointerId = event.getPointerId(index),
            finger = finger,
            erases = erases,
            startTime = event.eventTime,
            showing = page.currentShowing,
            viewport = viewport,
            limit = rawDrawingArea(view, toolbarHeight, page.penArea).limit,
            ink = liveInk(erases, viewport.zoom, fast),
            fast = fast,
        )
        add(event)
        view.requestUnbufferedDispatch(event)
    }

    private fun liveInk(erases: Boolean, zoom: Float, fast: Boolean): PenInk? {
        val mode = toolbarState.mode
        val setting = toolbarState.activePenSetting
        return when {
            (erases || mode == Mode.Erase) && toolbarState.eraser == Eraser.PEN ->
                PenInk(Pen.BALLPEN, ERASER_SWATH_WIDTH, Color.LTGRAY)
            erases || mode == Mode.Erase || mode == Mode.Select -> PenInk(Pen.BALLPEN, 3f / zoom, Color.GRAY)
            // The saved marker darkens what is under it. From a layer above the page that isn't possible.
            fast || toolbarState.pen == Pen.MARKER -> PenInk(toolbarState.pen, setting.strokeSize, setting.color)
            else -> null
        }
    }

    private fun add(event: MotionEvent) {
        val track = active ?: return
        val index = event.findPointerIndex(track.pointerId)
        if (index < 0 || !isCurrent(track) || !view.canWrite) return cancel()
        val before = track.points.size
        // Android puts several samples into one event.
        for (h in 0 until event.historySize) {
            event.getHistoricalPointerCoords(index, h, sample)
            addSample(track, event.getHistoricalEventTime(h))
        }
        event.getPointerCoords(index, sample)
        addSample(track, event.eventTime)
        if (track.points.size == before) return
        track.lastTime = event.eventTime
        val ink = track.ink
        if (track.fast && ink != null) {
            val added = track.points.subList(before, track.points.size).map(track.viewport::toPage)
            fastInk?.draw(FastInkView.Piece(ink, added, track.viewport, track.limit, event.eventTime))
        } else {
            exactInk.postInvalidateOnAnimation()
        }
    }

    private fun addSample(track: Active, time: Long) {
        if (!track.limit.contains(sample.x.toInt(), sample.y.toInt())) track.outside = true
        // Ends at the edge: coming back in would draw a line straight across the page.
        if (track.outside) return
        val last = track.points.lastOrNull()
        // The lift repeats the last place, often without pressure.
        if (last != null && last.x == sample.x && last.y == sample.y) return
        // Android's tilt is the angle from upright, towards [orientation], clockwise from the top.
        val tilt = Math.toDegrees(sample.getAxisValue(MotionEvent.AXIS_TILT).toDouble())
        val direction = sample.orientation.toDouble()
        val point = StrokePoint(
            x = sample.x,
            y = sample.y,
            pressure = sample.pressure.coerceIn(0f, 1f),
            tiltX = (tilt * sin(direction)).roundToInt().coerceIn(-90, 90),
            tiltY = (-tilt * cos(direction)).roundToInt().coerceIn(-90, 90),
            dt = (time - track.startTime).coerceIn(0L, DT_MAX_VALUE_MS).toUShort(),
        )
        if (last != null) fillGap(track.points, last, point)
        track.points += point
    }

    /**
     * The renderer of the saved fountain pen smooths over a number of points, not a distance. Without points
     * between those of a quick stroke, it pulls the corners in.
     */
    private fun fillGap(points: MutableList<StrokePoint>, from: StrokePoint, to: StrokePoint) {
        val pieces = ceil(hypot(to.x - from.x, to.y - from.y) / MAX_GAP_PX).toInt()
        for (i in 1 until pieces) {
            val part = i.toFloat() / pieces
            fun between(a: Int, b: Int) = (a + (b - a) * part).roundToInt()
            points += StrokePoint(
                x = from.x + (to.x - from.x) * part,
                y = from.y + (to.y - from.y) * part,
                pressure = (from.pressure ?: 1f).let { it + ((to.pressure ?: 1f) - it) * part },
                tiltX = between(from.tiltX ?: 0, to.tiltX ?: 0),
                tiltY = between(from.tiltY ?: 0, to.tiltY ?: 0),
                dt = between(from.dt?.toInt() ?: 0, to.dt?.toInt() ?: 0).toUShort(),
            )
        }
    }

    private fun isCurrent(track: Active) =
        track.showing == page.currentShowing && track.viewport == page.viewport.value

    private fun finish(event: MotionEvent) {
        add(event)
        val track = active ?: return
        if (track.points.isEmpty()) return cancel()
        track.bounds = calculateBoundingBox(track.points) { Pair(it.x, it.y) }.toRect()
        // Before the commit, which may post the page at once.
        active = null
        lifted += track
        val penTrack = PenTrack(
            points = track.points,
            startTime = track.startTime,
            endTime = event.eventTime,
            showing = track.showing,
            inkArea = Rect(track.bounds).apply { inset(-10, -10) },
        )
        if (track.erases) committer.eraseAlong(penTrack) else committer.commitTrack(penTrack)
        exactAge.report()
        fastInk?.age?.report()
    }

    /** [area] of the page (null: all of it) was posted: the strokes in it can lose their live ink. */
    fun pagePosted(area: Rect?) {
        active?.let { if (!isCurrent(it)) cancel() }
        if (lifted.removeAll { !isCurrent(it) }) hideLifted()
        val shown = lifted.filter { !it.posted && (area == null || area.contains(it.bounds)) }
        if (shown.isEmpty()) return
        shown.forEach { it.posted = true }
        scope.launch {
            delay(PAGE_SHOWN_AFTER)
            if (lifted.removeAll(shown)) hideLifted()
        }
    }

    /** Drops all live ink: the surface is going away. */
    fun reset() {
        cancel()
        lifted.clear()
        hideLifted()
    }

    /** Takes away the live ink of strokes that are on the page. [fastInk] is only cleared whole, so not during a stroke. */
    private fun hideLifted() {
        if (active?.fast != true && lifted.none { it.fast }) fastInk?.clear()
        exactInk.postInvalidateOnAnimation()
    }

    /** Drops the stroke under way, and its live ink. */
    fun cancel() {
        val track = active ?: return
        active = null
        if (track.fast) fastInk?.clear() else exactInk.postInvalidateOnAnimation()
    }

    /** Draws the live ink over the page, unless it is on [fastInk]. */
    fun draw(canvas: Canvas) {
        active?.let { if (!isCurrent(it)) cancel() }
        for (track in lifted) if (isCurrent(track)) draw(canvas, track)
        active?.let { track ->
            draw(canvas, track)
            if (!track.fast) exactAge.add(track.lastTime)
        }
    }

    private fun draw(canvas: Canvas, track: Active) {
        if (track.fast || track.points.isEmpty()) return
        canvas.withSave {
            val _ = clipRect(track.limit)
            scale(track.viewport.zoom, track.viewport.zoom)
            translate(-track.viewport.scroll.x, -track.viewport.scroll.y)
            val points = track.points.map(track.viewport::toPage)
            if (track.ink != null) track.ink.drawAll(this, points) else drawAsSaved(this, points)
        }
    }

    private fun drawAsSaved(canvas: Canvas, points: List<StrokePoint>) {
        val setting = toolbarState.activePenSetting
        val stroke = createStroke(page.currentPageId, points, setting.strokeSize, setting.color, toolbarState.pen)
        StrokeRenderers.current.drawStroke(canvas, stroke, Offset.Zero)
    }
}

/**
 * PROTOTYPE. Brings every touch of the editor to [AndroidPen], also a pen that comes after a resting palm:
 * the canvas itself never gets a touch that began with a finger. For trying this on a phone, a finger can
 * write too; two fingers still move the page.
 */
object PenTouches {
    var pen: AndroidPen? = null

    /** The touch under way is, or was, a stroke: no gesture is made of it. */
    var tookTouch = false
        private set

    fun onTouch(event: MotionEvent) {
        val isDown = event.actionMasked == MotionEvent.ACTION_DOWN
        val finger = isDown && GlobalAppSettings.current.fingerWrites && event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
        val writes = pen?.onTouch(event, finger) == true
        // A second finger ends the stroke of the first, and the two make a gesture.
        tookTouch = writes || (tookTouch && !isDown && event.pointerCount == 1)
    }
}
