package com.ethran.notable.editor.canvas

import android.graphics.Color
import android.graphics.Rect
import android.view.ViewConfiguration
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.toRect
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.drawing.largestShade
import com.ethran.notable.editor.ui.toolbar.TOOLBAR_HEIGHT
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.utils.DeviceCompat
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.calculateBoundingBox
import com.ethran.notable.editor.utils.copyInput
import com.ethran.notable.editor.utils.copyInputToSimplePointF
import com.ethran.notable.editor.utils.getModifiedStrokeEndpoints
import com.ethran.notable.editor.utils.handleDraw
import com.ethran.notable.editor.utils.handleErase
import com.ethran.notable.editor.utils.handleScribbleToErase
import com.ethran.notable.editor.utils.handleSelect
import com.ethran.notable.editor.utils.onSurfaceInit
import com.ethran.notable.editor.utils.penToStroke
import com.ethran.notable.editor.utils.rawDrawingArea
import com.ethran.notable.editor.utils.transformToLine
import com.ethran.notable.ui.convertDpToPixel
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.extension.isNullOrEmpty
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlin.math.hypot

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
                val width = liveWidth()
                pen.setStroke(
                    penToStroke(toolbarState.pen), width, toolbarState.activePenSetting.color
                )
                // Match the live square-pen nib angle to the dry render (+45°) so the calligraphy
                // stroke doesn't rotate on pen-up.
                if (toolbarState.pen == Pen.CALLIGRAPHY) {
                    pen.setCalligraphyAngle(angleDegrees = 45f, strokeWidth = width)
                }
            }

            // The hand eraser's feedback: a grey marker for the pen eraser, a dashed line for any
            // lasso. (The side-button eraser draws the firmware's own track, see configurePen.)
            Mode.Erase if toolbarState.eraser == Eraser.PEN ->
                pen.setStroke(penToStroke(Pen.MARKER), 30f, Color.GRAY)

            Mode.Erase, Mode.Select -> pen.setDashedStroke(width = 3f, color = Color.BLACK)
        }
    }

    /** The width to ask of the firmware, so that a stroke is as wide while it is written as once finished. */
    private fun liveWidth(): Float {
        // These two draw about 3 px wider than asked: of the screen while writing, of the page once
        // finished. The other pens are as wide as asked, or a multiple of it.
        val extra = when (toolbarState.pen) {
            Pen.FOUNTAIN, Pen.CHARCOAL -> 3f
            else -> 0f
        }
        return ((toolbarState.activePenSetting.strokeSize + extra) * page.zoom - extra).coerceAtLeast(0.1f)
    }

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

    private fun isTap(plist: TouchPointList): Boolean {
        val slop = ViewConfiguration.get(drawCanvas.context).scaledTouchSlop
        val first = plist.points.first()
        return plist.points.all { hypot(it.x - first.x, it.y - first.y) <= slop }
    }

    private fun onRawDrawingList(plist: TouchPointList) {
        val currentLastStrokeEndTime = lastStrokeEndTime
        lastStrokeEndTime = System.currentTimeMillis()
        val startTime = System.currentTimeMillis()
        val showing = takeGestureShowing()

        when (toolbarState.mode) {
            Mode.Erase -> onRawErasingList(plist, showing)
            // On the main thread, as drawing is: selecting draws into the page's screen bitmap.
            Mode.Select -> commitGesture("Selection", showing, plist, startTime) {
                val viewport = page.viewport.value
                val points = copyInputToSimplePointF(plist.points, viewport.scroll, viewport.zoom)
                // The first tap after a copy pastes on the pen tip; a stroke lassos.
                if (ClipboardStore.tapPastes && isTap(plist)) {
                    viewModel.pasteAt(Offset(points.first().x, points.first().y))
                } else {
                    handleSelect(
                        page = drawCanvas.page,
                        selection = drawCanvas.selection,
                        lassoMode = toolbarState.lassoMode,
                        points = points
                    )
                }
                drawCanvas.refreshUi(trackArea(plist))
            }

            Mode.Line -> commitGesture("Line", showing, plist, startTime) {
                val viewport = page.viewport.value
                val (startPoint, endPoint) = getModifiedStrokeEndpoints(
                    plist.points,
                    viewport.scroll,
                    viewport.zoom
                )
                val linePoints = transformToLine(startPoint, endPoint)

                val drawn = handleDraw(
                    drawCanvas.page,
                    page.currentPageId,
                    history,
                    toolbarState.activePenSetting.strokeSize,
                    toolbarState.activePenSetting.color,
                    toolbarState.pen,
                    linePoints
                )

                // On screen: the firmware's freehand track and the straight line drawn.
                drawCanvas.refreshUi(penTrackArea(plist).apply { drawn?.let { union(it) } })
            }

            Mode.Draw -> commitGesture("Stroke", showing, plist, startTime) {
                val viewport = page.viewport.value
                val scaledPoints =
                    copyInput(plist.points, viewport.scroll, viewport.zoom)
                val firstPointTime = plist.points.first().timestamp
                val erasedByScribbleDirtyRect = handleScribbleToErase(
                    page,
                    scaledPoints,
                    history,
                    toolbarState.pen,
                    toolbarState.activePenSetting.strokeSize,
                    toolbarState.activePenSetting.color,
                    currentLastStrokeEndTime,
                    firstPointTime
                )
                if (erasedByScribbleDirtyRect.isNullOrEmpty()) {
                    log.d("Drawing...")
                    // draw the stroke
                    val drawn = handleDraw(
                        drawCanvas.page,
                        page.currentPageId,
                        history,
                        toolbarState.activePenSetting.strokeSize,
                        toolbarState.activePenSetting.color,
                        toolbarState.pen,
                        scaledPoints
                    )
                    val strokeArea = penTrackArea(plist).apply { drawn?.let { union(it) } }
                    rawDrawing.strokeDrawn(strokeArea.toScreenArea())
                } else {
                    log.d("Erased by scribble, $erasedByScribbleDirtyRect")
                    // Union the scribble track (firmware screen coords) with the erased
                    // strokes' bounds so commitErase overwrites both in one pass while
                    // still frozen. Scribble is not drawn into the page bitmap — we only
                    // need the region to cover the firmware's live track.
                    val dirty = penTrackArea(plist).apply { union(erasedByScribbleDirtyRect) }
                    // Use areaErase=true for the longer 500ms settle (scribble is a large gesture).
                    rawDrawing.commitErase(dirty.toScreenArea(), areaErase = true)
                }
            }
        }
    }

    /**
     * Runs [commit] on the main thread under the drawing lock, if [showing] is still the one up and
     * loaded by then. Otherwise the gesture is dropped and only the firmware's ink is cleared.
     */
    private fun commitGesture(
        what: String,
        showing: Long,
        plist: TouchPointList,
        startTime: Long,
        commit: () -> Unit,
    ) {
        coroutineScope.launch(Dispatchers.Main.immediate) {
            val admitted = CanvasEventBus.drawingInProgress.withLock {
                log.d("lock obtained in ${System.currentTimeMillis() - startTime} ms")
                takesInput(showing).also { if (it) commit() }
            }
            if (!admitted) {
                log.i("$what dropped, its page is not shown any more or not loaded")
                drawCanvas.refreshUi(penTrackArea(plist))
            }
        }
    }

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
        val width = liveWidth()
        val reach = (width + largestShade(toolbarState.pen, width)).toInt()
        return trackArea(plist).apply { inset(-reach, -reach) }
    }

    private fun onRawErasingList(plist: TouchPointList?, showing: Long) {
        if (plist == null) return
        val strokeArea = trackArea(plist)
        if (!takesInput(showing)) {
            // Made on a page no longer shown, or not loaded yet: only the eraser track is cleared.
            log.i("Erasing dropped, its page is not shown any more or not loaded")
            rawDrawing.commitErase(
                strokeArea.toScreenArea(), areaErase = toolbarState.eraser.isLasso
            )
            return
        }
        val viewport = page.viewport.value
        val points = copyInputToSimplePointF(plist.points, viewport.scroll, viewport.zoom)

        val zoneEffected = handleErase(
            drawCanvas.page,
            history,
            points,
            eraser = toolbarState.eraser
        )

        // Single atomic commit of the whole touched region: the native eraser indicator
        // track spans strokeArea, the erased strokes' bounds are zoneEffected, so repainting
        // their union both wipes the indicator and shows the erased result in one pass.
        // commitErase blocks input, draws synchronously, then drops the firmware overlay so
        // indicator + strokes disappear together (no double refresh, no gap to draw into).
        val dirty = Rect(strokeArea)
        if (zoneEffected != null) dirty.union(zoneEffected)
        // Area (lasso/select) erase needs the longer 500ms settle; the
        // pen/marker erase uses the 150ms stroke settle.
        rawDrawing.commitErase(
            dirty.toScreenArea(), areaErase = toolbarState.eraser.isLasso
        )
    }

}