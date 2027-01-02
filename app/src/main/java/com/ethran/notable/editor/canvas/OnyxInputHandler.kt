package com.ethran.notable.editor.canvas

import android.graphics.Color
import android.graphics.Rect
import androidx.core.graphics.toRect
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.drawing.largestShade
import com.ethran.notable.editor.ui.toolbar.TOOLBAR_HEIGHT
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.utils.DeviceCompat
import com.ethran.notable.editor.utils.ERASER_SWATH_WIDTH
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.calculateBoundingBox
import com.ethran.notable.editor.utils.copyInput
import com.ethran.notable.editor.utils.getModifiedStrokeEndpoints
import com.ethran.notable.editor.utils.handleDraw
import com.ethran.notable.editor.utils.handleErase
import com.ethran.notable.editor.utils.handleScribbleToErase
import com.ethran.notable.editor.utils.handleSelect
import com.ethran.notable.editor.utils.liveStroke
import com.ethran.notable.editor.utils.onSurfaceInit
import com.ethran.notable.editor.utils.penToStroke
import com.ethran.notable.editor.utils.rawDrawingArea
import com.ethran.notable.editor.utils.transformToLine
import com.ethran.notable.ui.convertDpToPixel
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

class OnyxInputHandler(
    private val drawCanvas: DrawCanvas,
    private val page: PageView,
    private val viewModel: EditorViewModel,
    private val history: History,
    private val coroutineScope: CoroutineScope,
) {
    private var lastStrokeEndTime: Long = 0

    // The showing of a page that the gesture under way was made on. Another page can be up by the
    // time its points arrive, even when its pen-down does: then it is dropped.
    private var gestureShowing: Long? = null

    // Taken once per gesture, when its points arrive, also without a recorded pen-down.
    private fun takeGestureShowing(): Long =
        (gestureShowing ?: rawDrawing.penShowing).also { gestureShowing = null }

    // The pen is turned off once the page shown is not loaded, but only after the post that a swap
    // makes; a gesture committed in between is dropped here.
    private fun takesInput(showing: Long) = showing == page.currentShowing && page.pageReady
    private val log = ShipBook.getLogger("DrawCanvas")
    private val toolbarState get() = viewModel.toolbarState.value

    /** The owner of raw drawing on this surface ([DrawCanvas] builds it from [pen]). */
    private val rawDrawing get() = drawCanvas.rawDrawing

    private val inputCallback: RawInputCallback = object : RawInputCallback() {
        // Documentation: https://github.com/onyx-intl/OnyxAndroidDemo/blob/d3a1ffd3af231fe4de60a2a0da692c17cb35ce31/doc/Onyx-Pen-SDK.md#L40-L62
        // - pen : `onBeginRawDrawing()` -> `onRawDrawingTouchPointMoveReceived()` -> `onRawDrawingTouchPointListReceived()` -> `onEndRawDrawing()`
        // - erase :  `onBeginRawErasing()` -> `onRawErasingTouchPointMoveReceived()` -> `onRawErasingTouchPointListReceived()` -> `onEndRawErasing()`

        override fun onBeginRawDrawing(p0: Boolean, p1: TouchPoint?) {
            gestureShowing = rawDrawing.penShowing
        }

        override fun onEndRawDrawing(p0: Boolean, p1: TouchPoint?) {
        }

        override fun onRawDrawingTouchPointMoveReceived(p0: TouchPoint?) {
        }

        override fun onRawDrawingTouchPointListReceived(plist: TouchPointList) =
            onRawDrawingList(plist)


        // Handle button/eraser tip of the pen:
        override fun onBeginRawErasing(p0: Boolean, p1: TouchPoint?) {
            gestureShowing = rawDrawing.penShowing
            val pen = this@OnyxInputHandler.pen ?: return
            // Set again at each erase start. configurePen already set it when the pen came on;
            // whether this second call is needed has not been tested. It costs about 1 ms.
            pen.enableEraserTrack(toolbarState.eraser)
            // Width comes from the style's params, so this touches colour only, not thickness.
            pen.setEraserTrackColor()
        }

        override fun onEndRawErasing(p0: Boolean, p1: TouchPoint?) {
            updatePenAndStroke()
        }

        override fun onRawErasingTouchPointListReceived(plist: TouchPointList?) =
            onRawErasingList(plist, takeGestureShowing())

        override fun onRawErasingTouchPointMoveReceived(p0: TouchPoint?) {
        }
    }

    /** This surface's Onyx pen; null without one. Declared after [inputCallback], which it uses. */
    val pen: TouchHelperPenDevice? = createTouchHelper()?.let { helper ->
        TouchHelperPenDevice(helper, drawCanvas, inputCallback) {
            val toolbarHeight = if (toolbarState.isToolbarOpen)
                convertDpToPixel(TOOLBAR_HEIGHT, drawCanvas.context).toInt() else 0
            rawDrawingArea(drawCanvas, toolbarHeight, page.penArea)
        }
    }

    private fun createTouchHelper(): TouchHelper? {
        if (!DeviceCompat.isOnyxDevice) return null
        return try {
            val start = System.nanoTime()
            TouchHelper.create(drawCanvas, inputCallback).also {
                log.d("TouchHelper.create: %.1f ms".format((System.nanoTime() - start) / 1e6))
            }
        } catch (t: Throwable) {
            log.w("TouchHelper.create failed: ${t.message}")
            null
        }
    }

    fun updatePenAndStroke() {
        val pen = this.pen ?: return
        // it takes around 11 ms to run on Note 4c.
        log.i("Update pen and stroke")
        when (toolbarState.mode) {
            Mode.Draw, Mode.Line -> {
                val [style, width] = liveStroke()
                pen.setStroke(style, width, toolbarState.activePenSetting.color)
                // Match the live square-pen nib angle to the dry render (+45°) so the calligraphy
                // stroke doesn't rotate on pen-up.
                if (toolbarState.pen == Pen.CALLIGRAPHY) {
                    pen.setCalligraphyAngle(angleDegrees = 45f, strokeWidth = width)
                }
            }

            // The hand eraser leaves the same track as the side button's: light dots for the pen
            // eraser, a dashed line for the lasso.
            Mode.Erase -> when (toolbarState.eraser) {
                Eraser.PEN -> pen.setPenEraserStroke()
                Eraser.SELECT, Eraser.TRIM -> pen.setDashedStroke(width = 3f, color = Color.BLACK)
            }

            Mode.Select -> pen.setStroke(penToStroke(Pen.BALLPEN), 3f, Color.GRAY)
        }
    }

    /**
     * What the firmware draws the current pen's stroke with. It depends on the zoom, but a zoom turns the pen off, and
     * the pen asks again when it comes back on ([configurePen]).
     */
    private fun liveStroke() = liveStroke(toolbarState.pen, toolbarState.activePenSetting.strokeSize, page.zoom)

    /**
     * Configures the side-button eraser's track and the pen style for the current tool. Run by the
     * controller after every [PenDevice.resetPenDefaults], which clears them, and before the pen's
     * input comes on: SDK callbacks reach the UI thread after the firmware has started a stroke,
     * so this cannot wait for one. Also run when the tool changes.
     */
    fun configurePen() {
        val pen = this.pen ?: return
        pen.enableEraserTrack(toolbarState.eraser)
        updatePenAndStroke()
    }

    private var surfaceSetupJob: Job? = null

    fun updateActiveSurface() {
        // Takes at least 50ms on Note 4c, so bursts (toolbar change + surfaceCreated when the
        // editor opens) are coalesced: a newer request cancels one that has not started yet.
        log.i("Update editable surface")
        surfaceSetupJob?.cancel()
        surfaceSetupJob = coroutineScope.launch {
            // Before surfaceCreated there is nothing to set up (no surface, possibly zero size);
            // surfaceCreated calls this again once the surface exists.
            if (!drawCanvas.holder.surface.isValid) {
                log.d("Surface not ready, skipping surface setup")
                return@launch
            }
            onSurfaceInit(drawCanvas)
            // Recreates the session over the area outside the toolbar and turns the pen back on
            // if it should draw; the pen style is armed in the same step.
            rawDrawing.rebuildSession()
        }
    }

    private fun onRawDrawingList(plist: TouchPointList) {
        val inkArea = when (toolbarState.mode) {
            Mode.Draw, Mode.Line -> penTrackArea(plist)
            Mode.Select -> trackArea(plist)
            Mode.Erase -> eraserTrackArea(plist)
        }
        commitStroke(penTrack(plist, takeGestureShowing(), inkArea))
    }

    private fun onRawErasingList(plist: TouchPointList?, showing: Long) {
        if (plist == null) return
        commitErase(penTrack(plist, showing, eraserTrackArea(plist)))
    }

    private fun penTrack(plist: TouchPointList, showing: Long, inkArea: Rect) = PenTrack(
        points = copyInput(plist.points),
        startTime = plist.points.first().timestamp,
        endTime = System.currentTimeMillis(), // the clock of the SDK's timestamps
        showing = showing,
        inkArea = inkArea,
    )

    // The screen area the firmware drew [plist]'s track over.
    private fun trackArea(plist: TouchPointList): Rect {
        val padding = 10
        val boundingBox = (calculateBoundingBox(plist.points) { Pair(it.x, it.y) }).toRect()
        return Rect(
            boundingBox.left - padding,
            boundingBox.top - padding,
            boundingBox.right + padding,
            boundingBox.bottom + padding
        )
    }

    // The same for a track of the current pen. A tilted pencil or charcoal shades far beside it.
    private fun penTrackArea(plist: TouchPointList): Rect {
        val width = liveStroke().width
        val reach = (width + largestShade(toolbarState.pen, width)).toInt()
        return trackArea(plist).apply { inset(-reach, -reach) }
    }

    // The same for a track of the eraser. Half of it lies beside the points.
    private fun eraserTrackArea(plist: TouchPointList): Rect {
        val reach = (ERASER_SWATH_WIDTH / 2).toInt()
        return trackArea(plist).apply { inset(-reach, -reach) }
    }

    /** Does what the tool in the toolbar does with [track]: draws, selects or erases. */
    fun commitStroke(track: PenTrack) {
        val previousEndTime = lastStrokeEndTime
        lastStrokeEndTime = track.endTime

        when (toolbarState.mode) {
            Mode.Erase -> commitErase(track)
            // On the main thread, as drawing is: selecting draws into the page's screen bitmap.
            Mode.Select -> commitGesture("Selection", track) { select(track) }
            Mode.Line -> commitGesture("Line", track) { drawLine(track) }
            Mode.Draw -> commitGesture("Stroke", track) { drawOrScribble(track, previousEndTime) }
        }
    }

    /** Erases along [track] with the chosen eraser, whatever the tool in the toolbar is. */
    fun commitErase(track: PenTrack) {
        if (!takesInput(track.showing)) {
            // Made on a page no longer shown, or not loaded yet: only the eraser track is cleared.
            log.i("Erasing dropped, its page is not shown any more or not loaded")
            rawDrawing.commitErase(track.inkArea.toScreenArea(), byPen = true)
            return
        }
        val erased = handleErase(page, history, pathOnPage(track), eraser = toolbarState.eraser)

        // Single atomic commit of the whole touched region: the native eraser indicator
        // track spans inkArea, the erased strokes' bounds are in erased, so repainting
        // their union both wipes the indicator and shows the erased result in one pass.
        // commitErase blocks input, draws synchronously, then drops the firmware overlay so
        // indicator + strokes disappear together (no double refresh, no gap to draw into).
        rawDrawing.commitErase(inkAreaWith(track, erased).toScreenArea(), byPen = true)
    }

    /**
     * Runs [commit] on the main thread under the drawing lock, if the page of [track] is still the one
     * up and loaded by then. Otherwise the gesture is dropped and only its live ink is cleared.
     */
    private fun commitGesture(what: String, track: PenTrack, commit: () -> Unit) {
        val startTime = System.currentTimeMillis()
        coroutineScope.launch(Dispatchers.Main.immediate) {
            val admitted = CanvasEventBus.drawingInProgress.withLock {
                log.d("lock obtained in ${System.currentTimeMillis() - startTime} ms")
                takesInput(track.showing).also { if (it) commit() }
            }
            if (!admitted) {
                log.i("$what dropped, its page is not shown any more or not loaded")
                drawCanvas.refreshUi(track.inkArea)
            }
        }
    }

    private fun select(track: PenTrack) {
        handleSelect(
            page = page,
            selection = drawCanvas.selection,
            lassoMode = toolbarState.lassoMode,
            points = pathOnPage(track)
        )
        drawCanvas.refreshUi(track.inkArea)
    }

    private fun drawLine(track: PenTrack) {
        val viewport = page.viewport.value
        val [start, end] = getModifiedStrokeEndpoints(track.points)
        val drawn = draw(transformToLine(viewport.toPage(start), viewport.toPage(end)))
        // On screen: the firmware's freehand track and the straight line drawn.
        drawCanvas.refreshUi(inkAreaWith(track, drawn))
    }

    private fun drawOrScribble(track: PenTrack, previousEndTime: Long) {
        val viewport = page.viewport.value
        val points = track.points.map(viewport::toPage)
        val erased = handleScribbleToErase(
            page,
            points,
            history,
            toolbarState.pen,
            toolbarState.activePenSetting.strokeSize,
            toolbarState.activePenSetting.color,
            previousEndTime,
            track.startTime
        )
        if (erased == null || erased.isEmpty) {
            log.d("Drawing...")
            rawDrawing.strokeDrawn(inkAreaWith(track, draw(points)).toScreenArea())
        } else {
            log.d("Erased by scribble, $erased")
            // Union the scribble track (firmware screen coords) with the erased
            // strokes' bounds so commitErase overwrites both in one pass while
            // still frozen. Scribble is not drawn into the page bitmap — we only
            // need the region to cover the firmware's live track.
            rawDrawing.commitErase(inkAreaWith(track, erased).toScreenArea(), byPen = true)
        }
    }

    /** Draws a stroke of the current pen through [points] of the page. Returns where, on the screen. */
    private fun draw(points: List<StrokePoint>): Rect? = handleDraw(
        page,
        page.currentPageId,
        history,
        toolbarState.activePenSetting.strokeSize,
        toolbarState.activePenSetting.color,
        toolbarState.pen,
        points
    )

    private fun pathOnPage(track: PenTrack): List<SimplePointF> {
        val viewport = page.viewport.value
        return track.points.map { point -> viewport.toPage(point).let { SimplePointF(it.x, it.y) } }
    }

    /** The live ink of [track] and what it [changed] on the screen. */
    private fun inkAreaWith(track: PenTrack, changed: Rect?) =
        Rect(track.inkArea).apply { changed?.let { union(it) } }
}
