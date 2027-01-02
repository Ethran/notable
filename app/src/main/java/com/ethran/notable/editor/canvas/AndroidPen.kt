package com.ethran.notable.editor.canvas

import android.graphics.Color
import android.graphics.Rect
import android.view.MotionEvent
import androidx.core.graphics.toRect
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.utils.DT_MAX_VALUE_MS
import com.ethran.notable.editor.utils.DeviceCompat
import com.ethran.notable.editor.utils.ERASER_SWATH_WIDTH
import com.ethran.notable.editor.utils.EpdRefreshArbiter
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.interpolate
import com.ethran.notable.editor.utils.calculateBoundingBox
import com.ethran.notable.utils.onError
import kotlinx.coroutines.CoroutineScope
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

private const val MAX_GAP_PX = 4f
private const val FAST_REFRESH_AFTER_MS = 1000L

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
    private class ActiveStroke(
        val pointerId: Int,
        val erases: Boolean,
        val startTime: Long,
        val target: StrokeTarget,
    ) {
        val points = ArrayList<StrokePoint>() // on the screen
        var leftWritingArea = false
    }

    private var activeStroke: ActiveStroke? = null
        set(value) {
            field = value
            holdFastRefresh(value != null)
        }
    private var fastRefresh: EpdRefreshArbiter.Handle? = null
    private val sample = MotionEvent.PointerCoords()
    private val toolbarState get() = viewModel.toolbarState.value

    /** Takes [event] of any touch. Returns whether it is the pen's: it writes, or puts a selection down. */
    fun onTouch(event: MotionEvent): Boolean {
        val putsDown = view.putDownSelectionByPen(event)
        return handleStroke(event) || putsDown
    }

    private fun handleStroke(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelStroke() // a stroke whose end never came
                beginStroke(event)
            }
            MotionEvent.ACTION_POINTER_DOWN -> beginStroke(event)
            MotionEvent.ACTION_MOVE -> addPoints(event)
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val stroke = activeStroke ?: return false
                if (event.getPointerId(event.actionIndex) != stroke.pointerId) return true // a palm
                if (event.flags and MotionEvent.FLAG_CANCELED != 0) cancelStroke() else finishStroke(event)
                return true
            }
            MotionEvent.ACTION_CANCEL -> cancelStroke()
        }
        return activeStroke != null
    }

    private fun beginStroke(event: MotionEvent) {
        val index = event.actionIndex
        val tool = event.getToolType(index)
        val isPen = tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER
        if (activeStroke != null || !isPen || !view.androidPenMayWrite) return
        val erases = tool == MotionEvent.TOOL_TYPE_ERASER || event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0
        val viewport = page.viewport.value
        val target = StrokeTarget(page.currentPageId, page.currentShowing, viewport, view.writingArea().limit)
        activeStroke = ActiveStroke(event.getPointerId(index), erases, event.eventTime, target)
        liveInk.startStroke(StrokePreview(previewStyle(erases, viewport.zoom), target))
        addPoints(event)
        view.requestUnbufferedDispatch(event)
    }

    private fun previewStyle(erases: Boolean, zoom: Float): PreviewStyle {
        val mode = toolbarState.mode
        val setting = toolbarState.activePenSetting
        return when {
            (erases || mode == Mode.Erase) && toolbarState.eraser == Eraser.PEN ->
                PreviewStyle(Pen.BALLPEN, ERASER_SWATH_WIDTH, Color.LTGRAY)
            erases || mode == Mode.Erase || mode == Mode.Select -> PreviewStyle(Pen.BALLPEN, 3f / zoom, Color.GRAY)
            // The saved marker darkens what is under it. From a layer above the page that isn't possible.
            toolbarState.pen == Pen.MARKER ->
                PreviewStyle(Pen.BALLPEN, setting.strokeSize, setting.color, alpha = LIVE_MARKER_ALPHA)
            else -> PreviewStyle(toolbarState.pen, setting.strokeSize, setting.color)
        }
    }

    private fun addPoints(event: MotionEvent) {
        val stroke = activeStroke ?: return
        val index = event.findPointerIndex(stroke.pointerId)
        if (index < 0 || !stroke.target.isShownBy(page) || !view.androidPenMayWrite) return cancelStroke()
        val before = stroke.points.size
        // Android puts several samples into one event.
        for (h in 0 until event.historySize) {
            event.getHistoricalPointerCoords(index, h, sample)
            addSample(stroke, event.getHistoricalEventTime(h))
        }
        event.getPointerCoords(index, sample)
        addSample(stroke, event.eventTime)
        if (stroke.points.size > before) liveInk.addPoints(stroke.points.subList(before, stroke.points.size))
    }

    private fun addSample(stroke: ActiveStroke, time: Long) {
        if (!stroke.target.writingArea.contains(sample.x.toInt(), sample.y.toInt())) stroke.leftWritingArea = true
        // Ends at the edge: coming back in would draw a line straight across the page.
        if (stroke.leftWritingArea) return
        val last = stroke.points.lastOrNull()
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
            dt = (time - stroke.startTime).coerceIn(0L, DT_MAX_VALUE_MS).toUShort(),
        )
        if (last != null) fillGap(stroke.points, last, point)
        stroke.points += point
    }

    /**
     * The renderer of the saved fountain pen smooths over a number of points, not a distance. Without points
     * between those of a quick stroke, it pulls the corners in. They are part of the edit, whatever the live ink
     * is: they are saved, and scribble to erase counts them.
     */
    private fun fillGap(points: MutableList<StrokePoint>, from: StrokePoint, to: StrokePoint) {
        val pieces = ceil(hypot(to.x - from.x, to.y - from.y) / MAX_GAP_PX).toInt()
        for (i in 1 until pieces) points += interpolate(from, to, i.toFloat() / pieces)
    }

    /** E-ink shows live ink in time only in its fast mode. It stays on between the strokes of a word. */
    private fun holdFastRefresh(writes: Boolean) {
        if (!DeviceCompat.isOnyxDevice) return
        if (writes) {
            if (fastRefresh == null) fastRefresh = EpdRefreshArbiter.acquire("android-pen")
        } else {
            fastRefresh?.releaseAfterMillis(FAST_REFRESH_AFTER_MS)
            fastRefresh = null
        }
    }

    private fun finishStroke(event: MotionEvent) {
        addPoints(event)
        val stroke = activeStroke ?: return
        if (stroke.points.isEmpty()) return cancelStroke()
        // A tap in one place. Most pens draw nothing for one point, and the pencil nothing for the same one twice.
        stroke.points.singleOrNull()?.let {
            stroke.points += it.copy(x = it.x + 1)
            liveInk.addPoints(stroke.points.takeLast(1))
        }
        val inkArea = calculateBoundingBox(stroke.points) { Pair(it.x, it.y) }.toRect().apply { inset(-10, -10) }
        // Before the commit, which may post the page at once.
        activeStroke = null
        liveInk.finishStroke(inkArea)
        val penTrack = PenTrack(
            points = stroke.points,
            startTime = stroke.startTime,
            endTime = event.eventTime,
            showing = stroke.target.showing,
            inkArea = inkArea,
        )
        if (stroke.erases) committer.eraseAlong(penTrack) else committer.commitTrack(penTrack)
    }

    /** [area] of the page (null: all of it) was posted. */
    fun pagePosted(area: Rect?) {
        activeStroke?.let { if (!it.target.isShownBy(page)) cancelStroke() }
        liveInk.pagePosted(area)
    }

    /** Drops the stroke under way, and its live ink. */
    fun cancelStroke() {
        activeStroke = null
        liveInk.cancelStroke()
    }

    override fun openSession() {
        if (DeviceCompat.isOnyxDevice) turnOffLeftoverOnyxPen(view).onError { viewModel.showHint(it.userMessage, PEN_ERROR_SHOWN_MS) }
    }

    /** The surface is going away: drops all live ink too. */
    override fun closeSession() {
        activeStroke = null
        liveInk.clear()
    }
}
