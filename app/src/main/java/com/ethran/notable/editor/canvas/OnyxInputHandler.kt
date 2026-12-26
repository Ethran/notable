package com.ethran.notable.editor.canvas

import androidx.core.graphics.toRect
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.ToolbarUiState
import com.ethran.notable.editor.drawing.largestShade
import com.ethran.notable.editor.ui.toolbar.TOOLBAR_HEIGHT
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.utils.DeviceCompat
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.calculateBoundingBox
import com.ethran.notable.editor.utils.copyInput
import com.ethran.notable.editor.utils.copyInputToSimplePointF
import com.ethran.notable.editor.utils.getModifiedStrokeEndpoints
import com.ethran.notable.editor.utils.handleDraw
import com.ethran.notable.editor.utils.handleErase
import com.ethran.notable.editor.utils.handleScribbleToErase
import com.ethran.notable.editor.utils.handleSelect
import com.ethran.notable.editor.utils.transformToLine
import com.ethran.notable.ui.convertDpToPixel
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import io.shipbook.shipbooksdk.ShipBook

class OnyxInputHandler(
    private val drawCanvas: DrawCanvas,
    private val page: PageView,
    private val viewModel: EditorViewModel,
    private val history: History,
) {
    private var lastStrokeEndTime: Long = 0

    /**
     * The page and the tool when the pen went down. If the page has changed when the points arrive,
     * they are dropped. Another tool is for the next stroke.
     */
    private class Gesture(val pageId: String, val tool: ToolbarUiState)

    private fun newGesture() = Gesture(page.currentPageId, viewModel.toolbarState.value)

    /** The gesture under way. */
    private var gesture: Gesture? = null

    // Taken once per gesture, when its points arrive; without a recorded pen-down, a new one.
    private fun takeGesture(): Gesture = (gesture ?: newGesture()).also { gesture = null }

    // The pen is turned off once the page shown is not loaded, but only after the post that a swap
    // makes; a gesture committed in between is dropped here.
    private fun takesInput(pageId: String) = pageId == page.currentPageId && page.pageReady
    private val log = ShipBook.getLogger("DrawCanvas")

    /** The owner of raw drawing on this surface ([DrawCanvas] builds it from [pen]). */
    private val rawDrawing get() = drawCanvas.rawDrawing

    private val inputCallback: RawInputCallback = object : RawInputCallback() {
        // Documentation: https://github.com/onyx-intl/OnyxAndroidDemo/blob/d3a1ffd3af231fe4de60a2a0da692c17cb35ce31/doc/Onyx-Pen-SDK.md#L40-L62
        // - pen : `onBeginRawDrawing()` -> `onRawDrawingTouchPointMoveReceived()` -> `onRawDrawingTouchPointListReceived()` -> `onEndRawDrawing()`
        // - erase :  `onBeginRawErasing()` -> `onRawErasingTouchPointMoveReceived()` -> `onRawErasingTouchPointListReceived()` -> `onEndRawErasing()`

        override fun onBeginRawDrawing(p0: Boolean, p1: TouchPoint?) {
            rawDrawing.penTouched()
            gesture = newGesture()
        }

        override fun onEndRawDrawing(p0: Boolean, p1: TouchPoint?) = rawDrawing.penLifted()

        override fun onRawDrawingTouchPointMoveReceived(p0: TouchPoint?) {
        }

        override fun onRawDrawingTouchPointListReceived(plist: TouchPointList) =
            onRawDrawingList(plist)


        // Handle button/eraser tip of the pen:
        override fun onBeginRawErasing(p0: Boolean, p1: TouchPoint?) {
            rawDrawing.penTouched(erasing = true)
            gesture = newGesture()
        }

        override fun onEndRawErasing(p0: Boolean, p1: TouchPoint?) = rawDrawing.penLifted(erasing = true)

        override fun onRawErasingTouchPointListReceived(plist: TouchPointList?) =
            onRawErasingList(plist, takeGesture())

        override fun onRawErasingTouchPointMoveReceived(p0: TouchPoint?) {
        }
    }

    /** This surface's Onyx pen; null without one. Declared after [inputCallback], which it uses. */
    val pen: TouchHelperPenDevice? =
        createTouchHelper()?.let { helper -> TouchHelperPenDevice(helper, drawCanvas, inputCallback) }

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

    /** How the pen should draw now, and where: read for each pass of the controller. */
    fun penSetup(): PenSetup {
        val state = viewModel.toolbarState.value
        return PenSetup(
            stroke = state.liveStroke(page.zoom),
            eraser = state.eraser,
            area = penArea(
                drawCanvas.width, drawCanvas.height, page.penArea,
                toolbarHeight = if (state.isToolbarOpen) convertDpToPixel(TOOLBAR_HEIGHT, drawCanvas.context).toInt() else 0,
                toolbarOnTop = GlobalAppSettings.current.toolbarPosition == AppSettings.Position.Top,
            ),
        )
    }

    private fun onRawDrawingList(plist: TouchPointList) {
        val currentLastStrokeEndTime = lastStrokeEndTime
        lastStrokeEndTime = System.currentTimeMillis()
        val gesture = takeGesture()
        val pageId = gesture.pageId
        val tool = gesture.tool

        when (tool.mode) {
            Mode.Erase -> onRawErasingList(plist, gesture)
            Mode.Select -> commitGesture("Selection", gesture, plist) {
                val viewport = page.viewport.value
                val points = copyInputToSimplePointF(plist.points, viewport.scroll, viewport.zoom)
                handleSelect(
                    page = drawCanvas.page,
                    selection = drawCanvas.selection,
                    lassoMode = tool.lassoMode,
                    points = points
                )
                rawDrawing.clearTrack(trackArea(plist))
            }

            Mode.Line -> commitGesture("Line", gesture, plist) {
                val viewport = page.viewport.value
                val (startPoint, endPoint) = getModifiedStrokeEndpoints(
                    plist.points,
                    viewport.scroll,
                    viewport.zoom
                )
                val linePoints = transformToLine(startPoint, endPoint)

                val _ = handleDraw(
                    drawCanvas.page,
                    pageId,
                    history,
                    tool.activePenSetting.strokeSize,
                    tool.activePenSetting.color,
                    tool.pen,
                    linePoints
                )

                // The firmware drew it freehand.
                rawDrawing.clearTrack(penTrackArea(plist, tool))
            }

            Mode.Draw -> commitGesture("Stroke", gesture, plist) {
                val viewport = page.viewport.value
                val scaledPoints =
                    copyInput(plist.points, viewport.scroll, viewport.zoom)
                val firstPointTime = plist.points.first().timestamp
                val erased = handleScribbleToErase(
                    page,
                    scaledPoints,
                    history,
                    tool.pen,
                    tool.activePenSetting.strokeSize,
                    tool.activePenSetting.color,
                    currentLastStrokeEndTime,
                    firstPointTime
                )
                if (erased) {
                    // The scribble is not in the page, its track goes with the strokes.
                    log.d("Erased by scribble")
                    rawDrawing.clearTrack(penTrackArea(plist, tool))
                } else {
                    log.d("Drawing...")
                    rawDrawing.drawnByPen {
                        val _ = handleDraw(
                            drawCanvas.page,
                            pageId,
                            history,
                            tool.activePenSetting.strokeSize,
                            tool.activePenSetting.color,
                            tool.pen,
                            scaledPoints
                        )
                    }
                }
            }
        }
    }

    /**
     * Runs [commit] if the page of [gesture] is still shown and loaded. Otherwise the gesture is
     * dropped and only the firmware's ink is cleared.
     */
    private fun commitGesture(what: String, gesture: Gesture, plist: TouchPointList, commit: () -> Unit) {
        if (takesInput(gesture.pageId)) return commit()
        log.i("$what made on page ${gesture.pageId} dropped, it is not shown or not loaded")
        rawDrawing.clearTrack(penTrackArea(plist, gesture.tool))
    }

    // The screen area the firmware drew [plist]'s track over.
    private fun trackArea(plist: TouchPointList): ScreenArea {
        val padding = 10
        val boundingBox = (calculateBoundingBox(plist.points) { Pair(it.x, it.y) }).toRect()
        return ScreenArea(
            boundingBox.left - padding,
            boundingBox.top - padding,
            boundingBox.right + padding,
            boundingBox.bottom + padding
        )
    }

    // The same for a track of the pen of [tool]. A tilted pencil or charcoal shades far beside it.
    private fun penTrackArea(plist: TouchPointList, tool: ToolbarUiState): ScreenArea {
        val width = tool.liveWidth(page.zoom)
        val reach = (width + largestShade(tool.pen, width)).toInt()
        return trackArea(plist).let { ScreenArea(it.left - reach, it.top - reach, it.right + reach, it.bottom + reach) }
    }

    private fun onRawErasingList(plist: TouchPointList?, gesture: Gesture) {
        if (plist == null) return
        if (takesInput(gesture.pageId)) {
            val viewport = page.viewport.value
            val points = copyInputToSimplePointF(plist.points, viewport.scroll, viewport.zoom)
            handleErase(drawCanvas.page, history, points, eraser = gesture.tool.eraser)
        } else {
            log.i("Erasing made on page ${gesture.pageId} dropped, it is not shown or not loaded")
        }
        // In one post with what was erased.
        rawDrawing.clearTrack(trackArea(plist), faint = !gesture.tool.eraser.isLasso)
    }

}