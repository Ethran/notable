package com.ethran.notable.editor.canvas

import android.graphics.Color
import android.graphics.Rect
import androidx.core.graphics.toRect
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.drawing.largestShade
import com.ethran.notable.editor.ui.toolbar.TOOLBAR_HEIGHT
import com.ethran.notable.editor.utils.DeviceCompat
import com.ethran.notable.editor.utils.ERASER_SWATH_WIDTH
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.calculateBoundingBox
import com.ethran.notable.editor.utils.toScreenPoints
import com.ethran.notable.editor.utils.liveStroke
import com.ethran.notable.editor.utils.onSurfaceInit
import com.ethran.notable.editor.utils.penToStroke
import com.ethran.notable.editor.utils.rawDrawingArea
import com.ethran.notable.ui.convertDpToPixel
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class OnyxInputHandler(
    private val drawCanvas: DrawCanvas,
    private val page: PageView,
    private val viewModel: EditorViewModel,
    private val committer: StrokeCommitter,
    private val coroutineScope: CoroutineScope,
) {
    // The showing of a page that the pen's track under way was made on. Another page can be up by the
    // time its points arrive, even when its pen-down does: then it is dropped.
    private var trackShowing: Long? = null

    // Taken once per track, when its points arrive, also without a recorded pen-down.
    private fun takeTrackShowing(): Long =
        (trackShowing ?: rawDrawing.penShowing).also { trackShowing = null }

    private val log = ShipBook.getLogger("DrawCanvas")
    private val toolbarState get() = viewModel.toolbarState.value

    /** The owner of raw drawing on this surface ([DrawCanvas] builds it from [pen]). */
    private val rawDrawing get() = drawCanvas.rawDrawing

    private val inputCallback: RawInputCallback = object : RawInputCallback() {
        // Documentation: https://github.com/onyx-intl/OnyxAndroidDemo/blob/d3a1ffd3af231fe4de60a2a0da692c17cb35ce31/doc/Onyx-Pen-SDK.md#L40-L62
        // - pen : `onBeginRawDrawing()` -> `onRawDrawingTouchPointMoveReceived()` -> `onRawDrawingTouchPointListReceived()` -> `onEndRawDrawing()`
        // - erase :  `onBeginRawErasing()` -> `onRawErasingTouchPointMoveReceived()` -> `onRawErasingTouchPointListReceived()` -> `onEndRawErasing()`

        override fun onBeginRawDrawing(p0: Boolean, p1: TouchPoint?) {
            trackShowing = rawDrawing.penShowing
        }

        override fun onEndRawDrawing(p0: Boolean, p1: TouchPoint?) {
        }

        override fun onRawDrawingTouchPointMoveReceived(p0: TouchPoint?) {
        }

        override fun onRawDrawingTouchPointListReceived(plist: TouchPointList) =
            onRawDrawingList(plist)


        // Handle button/eraser tip of the pen:
        override fun onBeginRawErasing(p0: Boolean, p1: TouchPoint?) {
            trackShowing = rawDrawing.penShowing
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
            onRawErasingList(plist, takeTrackShowing())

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
        if (!DeviceCompat.isOnyxDevice || GlobalAppSettings.current.androidPenOnBoox) return null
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
        // First of all: scribble-to-erase counts the pause before the next stroke from here.
        val endTime = System.currentTimeMillis()
        val inkArea = when (toolbarState.mode) {
            Mode.Draw, Mode.Line -> penTrackArea(plist)
            Mode.Select -> trackArea(plist)
            Mode.Erase -> eraserTrackArea(plist)
        }
        committer.commitTrack(penTrack(plist, endTime, takeTrackShowing(), inkArea))
    }

    private fun onRawErasingList(plist: TouchPointList?, showing: Long) {
        if (plist == null) return
        val endTime = System.currentTimeMillis()
        committer.eraseAlong(penTrack(plist, endTime, showing, eraserTrackArea(plist)))
    }

    private fun penTrack(plist: TouchPointList, endTime: Long, showing: Long, inkArea: Rect) = PenTrack(
        points = plist.points.toScreenPoints(),
        startTime = plist.points.first().timestamp, // of the same clock as endTime
        endTime = endTime,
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
}
