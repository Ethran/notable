package com.ethran.notable.editor.canvas

import android.graphics.Color
import android.graphics.Rect
import android.view.MotionEvent
import androidx.core.graphics.toRect
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.ui.toolbar.TOOLBAR_HEIGHT
import com.ethran.notable.editor.utils.DT_MAX_VALUE_MS
import com.ethran.notable.editor.utils.DeviceCompat
import com.ethran.notable.editor.utils.ERASER_SWATH_WIDTH
import com.ethran.notable.editor.utils.EpdRefreshArbiter
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.calculateBoundingBox
import com.ethran.notable.editor.utils.rawDrawingArea
import com.ethran.notable.ui.convertDpToPixel
import kotlinx.coroutines.CoroutineScope
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

private const val MAX_GAP_PX = 4f
private const val FAST_SCREEN_AFTER_MS = 1000L

// As strong as the saved marker ([com.ethran.notable.editor.drawing.MarkerTint]).
private const val LIVE_MARKER_ALPHA = 102

/**
 * The pen of a device without an Onyx pen: reads Android's events, shows them with
 * [LiveInk] and hands each finished track to [StrokeCommitter]. Main thread.
 */
class AndroidPen(
    private val view: DrawCanvas,
    private val page: PageView,
    private val viewModel: EditorViewModel,
    private val committer: StrokeCommitter,
    scope: CoroutineScope,
) : PenDevice by NoPenDevice {
    /** Shows the strokes while they are written. */
    val liveInk = LiveInk(view, page, scope)

    /** The stroke under way. */
    private class Active(
        val pointerId: Int,
        val finger: Boolean,
        val erases: Boolean,
        val startTime: Long,
        val showing: Long,
        val viewport: PageViewport,
        val limit: Rect,
    ) {
        val points = ArrayList<StrokePoint>() // on the screen
        var outside = false
    }

    private var active: Active? = null
        set(value) {
            field = value
            holdFastScreen(value != null)
        }
    private var fastScreen: EpdRefreshArbiter.Handle? = null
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
        val writes = finger || tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER
        if (active != null || !writes || !view.canWrite) return
        val erases = tool == MotionEvent.TOOL_TYPE_ERASER || event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0
        val toolbarHeight = if (toolbarState.isToolbarOpen) convertDpToPixel(TOOLBAR_HEIGHT, view.context).toInt() else 0
        val viewport = page.viewport.value
        val limit = rawDrawingArea(view, toolbarHeight, page.penArea).limit
        active = Active(
            pointerId = event.getPointerId(index),
            finger = finger,
            erases = erases,
            startTime = event.eventTime,
            showing = page.currentShowing,
            viewport = viewport,
            limit = limit,
        )
        liveInk.start(LiveStroke(look(erases, viewport.zoom), page.currentPageId, page.currentShowing, viewport, limit))
        add(event)
        view.requestUnbufferedDispatch(event)
    }

    private fun look(erases: Boolean, zoom: Float): LiveLook {
        val mode = toolbarState.mode
        val setting = toolbarState.activePenSetting
        return when {
            (erases || mode == Mode.Erase) && toolbarState.eraser == Eraser.PEN ->
                LiveLook(Pen.BALLPEN, ERASER_SWATH_WIDTH, Color.LTGRAY)
            erases || mode == Mode.Erase || mode == Mode.Select -> LiveLook(Pen.BALLPEN, 3f / zoom, Color.GRAY)
            // The saved marker darkens what is under it. From a layer above the page that isn't possible.
            toolbarState.pen == Pen.MARKER ->
                LiveLook(Pen.BALLPEN, setting.strokeSize, setting.color, alpha = LIVE_MARKER_ALPHA)
            else -> LiveLook(toolbarState.pen, setting.strokeSize, setting.color)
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
        if (track.points.size > before) liveInk.add(track.points.subList(before, track.points.size))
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

    /** E-ink shows live ink in time only in its fast mode. It stays on between the strokes of a word. */
    private fun holdFastScreen(writes: Boolean) {
        if (!DeviceCompat.isOnyxDevice) return
        if (writes) {
            if (fastScreen == null) fastScreen = EpdRefreshArbiter.acquire("android-pen")
        } else {
            fastScreen?.releaseAfterMillis(FAST_SCREEN_AFTER_MS)
            fastScreen = null
        }
    }

    private fun isCurrent(track: Active) =
        track.showing == page.currentShowing && track.viewport == page.viewport.value

    private fun finish(event: MotionEvent) {
        add(event)
        val track = active ?: return
        if (track.points.isEmpty()) return cancel()
        // Before the commit, which may post the page at once.
        active = null
        liveInk.lift()
        val penTrack = PenTrack(
            points = track.points,
            startTime = track.startTime,
            endTime = event.eventTime,
            showing = track.showing,
            inkArea = calculateBoundingBox(track.points) { Pair(it.x, it.y) }.toRect().apply { inset(-10, -10) },
        )
        if (track.erases) committer.eraseAlong(penTrack) else committer.commitTrack(penTrack)
    }

    /** [area] of the page (null: all of it) was posted. */
    fun pagePosted(area: Rect?) {
        active?.let { if (!isCurrent(it)) cancel() }
        liveInk.pagePosted(area)
    }

    /** Drops the stroke under way, and its live ink. */
    fun cancel() {
        active = null
        liveInk.cancel()
    }

    override fun openSession() {
        if (DeviceCompat.isOnyxDevice) turnOffLeftOnyxPen(view)
    }

    /** The surface is going away: drops all live ink too. */
    override fun closeSession() {
        active = null
        liveInk.clear()
    }
}
