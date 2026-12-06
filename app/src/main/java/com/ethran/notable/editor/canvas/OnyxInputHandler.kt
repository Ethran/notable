package com.ethran.notable.editor.canvas

import android.graphics.BlendMode
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.core.graphics.toRect
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.state.Shape
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.utils.DeviceCompat
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.calculateBoundingBox
import com.ethran.notable.editor.utils.copyInput
import com.ethran.notable.editor.utils.copyInputToSimplePointF
import com.ethran.notable.editor.utils.handleDraw
import com.ethran.notable.editor.utils.handleErase
import com.ethran.notable.editor.utils.handleScribbleToErase
import com.ethran.notable.editor.utils.handleSelect
import com.ethran.notable.editor.utils.onSurfaceInit
import com.ethran.notable.editor.utils.penToStroke
import com.ethran.notable.editor.utils.rawDrawingArea
import com.ethran.notable.editor.utils.transformToLine
import com.ethran.notable.editor.canvas.rectify.BandPaintSpec
import com.ethran.notable.editor.canvas.rectify.toPoint2D
import com.ethran.notable.editor.canvas.rectify.PenStrokeRectifier
import com.ethran.notable.editor.canvas.rectify.Point2D
import com.ethran.notable.editor.canvas.rectify.RectBounds
import com.ethran.notable.editor.canvas.rectify.RectifyCommit
import com.ethran.notable.editor.canvas.rectify.RectifyRenderer
import com.ethran.notable.editor.canvas.rectify.RectifyThresholds
import com.ethran.notable.editor.canvas.rectify.toPageStrokePoint
import com.ethran.notable.editor.canvas.rectify.rectifyBandStroke
import com.ethran.notable.editor.canvas.rectify.toRect
import com.ethran.notable.editor.canvas.shape.DragShape
import com.ethran.notable.editor.canvas.shape.ShapeCommit
import com.ethran.notable.editor.canvas.shape.ShapeGesture
import com.ethran.notable.editor.canvas.shape.ShapeRenderer
import com.ethran.notable.editor.canvas.shape.ShapeThresholds
import com.ethran.notable.editor.canvas.shape.shapePreviewStroke
import com.ethran.notable.editor.canvas.shape.shapeStrokePoints
import com.ethran.notable.editor.drawing.onyx.OnyxStrokeRenderer
import com.ethran.notable.editor.utils.rawInputMaxPressure
import com.ethran.notable.ui.convertDpToPixel
import com.ethran.notable.ui.pixelsPerMillimetre
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.extension.isNullOrEmpty
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration.Companion.milliseconds

class OnyxInputHandler(
    private val drawCanvas: DrawCanvas,
    private val page: PageView,
    private val viewModel: EditorViewModel,
    private val history: History,
    private val coroutineScope: CoroutineScope,
) {
    private var lastStrokeEndTime: Long = 0

    // The page the pen went down on, for the gesture under way. Pen callbacks arrive on the main
    // thread, as page swaps do, so a page changed in the middle of a gesture is seen when the
    // gesture's points arrive, and a stroke, erase or selection is dropped.
    private var penDownPageId: String? = null

    // Taken once per gesture, when its points arrive; without a recorded pen-down, the page shown.
    private fun takeGesturePageId(): String =
        (penDownPageId ?: page.currentPageId).also { penDownPageId = null }

    private val log = ShipBook.getLogger("DrawCanvas")
    private val toolbarState get() = viewModel.toolbarState.value

    /** The owner of raw drawing on this surface ([DrawCanvas] builds it from [pen]). */
    private val rawDrawing get() = drawCanvas.rawDrawing

    private val pxPerMm = pixelsPerMillimetre(drawCanvas.context)

    /** The rectify gesture's whole rule — dwell, straightness, band bounds, push throttle, commit point. */
    private val rectifier = PenStrokeRectifier(
        now = { System.currentTimeMillis() },
        renderer = OnyxRectifyRenderer(),
        thresholds = RectifyThresholds().resolve(pxPerMm),
        surfaceSize = { page.viewWidth to page.viewHeight },
        // In millimetres, the unit RectifyThresholds is tuned in.
        onDwell = { path, straight ->
            log.d(
                "Rectify dwell: straight=$straight, A-B %.1f mm, path %.1f mm, deviation %.2f mm".format(
                    path.chordPx / pxPerMm, path.lengthPx / pxPerMm, path.deviationPx / pxPerMm,
                )
            )
        },
    )

    /** True while the pen's gesture is being rectified into a straight line. */
    private val rectifyMode get() = rectifier.isActive

    /**
     * Pushes over the firmware layer and draws the band as described by the paint spec; the blit
     * that wipes the previous band happens inside `drawOverFirmware`.
     */
    private inner class OnyxRectifyRenderer : RectifyRenderer {

        override fun clearFirmwareLayer(area: RectBounds) {
            drawCanvas.drawOverFirmware(area.toRect(), inset = 0) { /* blit only */ }
        }

        override fun drawBand(
            a: Point2D,
            b: Point2D,
            spec: BandPaintSpec,
            dirty: RectBounds,
        ): Boolean {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                strokeWidth = spec.strokeWidthPx
                color = spec.color
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND

                // To have translucent highlighter during rectify
                if (spec.darken) blendMode = BlendMode.DARKEN
            }
            val pushed = drawCanvas.drawOverFirmware(dirty.toRect()) { canvas ->
                if (spec.stamped) drawStampedBand(canvas, a, b, spec)
                else canvas.drawLine(a.x, a.y, b.x, b.y, paint)
            }
            return pushed != null
        }

        override fun finishBand(sincePushMs: Long) {
            // A forced push of a stroke's size, like a stroke erase's.
            endOverlayAfter(DeviceCompat.eraseSettleMillis(areaErase = false) - sincePushMs)
        }

        /** Stamps the band through the pen's own wrapper, via the dry renderer, so panel and page match. */
        private fun drawStampedBand(
            canvas: Canvas,
            a: Point2D,
            b: Point2D,
            spec: BandPaintSpec,
        ) {
            val viewport = page.viewport.value
            val stroke = rectifyBandStroke(
                spec = spec,
                a = a,
                b = b,
                scroll = viewport.scroll,
                zoom = viewport.zoom,
            )
            drawPageStroke(canvas, stroke)
        }

        override fun wipeBand() {
            drawCanvas.clearOverFirmware()
        }

        // Render off, input on: turning the pen off would drop the rest of the gesture. With the
        // pen already off no overlay starts, so every push is refused and the gesture given up.
        override var rawDrawingRenderEnabled: Boolean
            get() = !rawDrawing.overlayActive
            set(value) {
                if (value) rawDrawing.endOverlay() else rawDrawing.beginOverlay()
            }
    }

    /** Draws [stroke], in page coordinates, on the surface's screen-space [canvas]. */
    private fun drawPageStroke(canvas: Canvas, stroke: Stroke) {
        val viewport = page.viewport.value
        // The surface is screen space, so the page transform is applied by hand as PageView sets it up.
        canvas.save()
        canvas.scale(viewport.zoom, viewport.zoom)
        canvas.translate(-viewport.scroll.x, -viewport.scroll.y)
        OnyxStrokeRenderer.drawStroke(canvas, stroke, Offset.Zero)
        canvas.restore()
    }

    private val shapeThresholds =
        ShapeThresholds().resolve(pxPerMm)

    /** The Shape tool's gesture: the shape being dragged and when to show it. */
    private val shapeGesture = ShapeGesture(
        now = { System.currentTimeMillis() },
        renderer = OnyxShapeRenderer(),
        thresholds = shapeThresholds,
    )

    /** The pen went down in Shape mode: its points draw no freehand stroke. */
    private var penDrawsShape = false

    /** Gives the firmware its render back once the last push of a line or shape has settled. */
    private var overlayEnd: Job? = null

    /** Ends the overlay in [millis]; the next pen-down ends it sooner. */
    private fun endOverlayAfter(millis: Long) {
        overlayEnd?.cancel()
        overlayEnd = null
        if (millis <= 0) {
            rawDrawing.endOverlay()
            return
        }
        overlayEnd = coroutineScope.launch {
            delay(millis.milliseconds)
            rawDrawing.endOverlay()
        }
    }

    private inner class OnyxShapeRenderer : ShapeRenderer {

        // With the pen off no overlay starts: nothing is previewed, the shape is still drawn.
        override fun begin() {
            rawDrawing.beginOverlay()
        }

        override fun draw(shape: DragShape, outline: Boolean, dirty: RectBounds) {
            drawCanvas.drawOverFirmware(dirty.toRect()) { canvas ->
                canvas.save()
                // A shape, unlike the pen, can reach past the sheet or under the toolbar.
                val area = page.penArea
                canvas.clipRect(area.left, area.top, area.right, area.bottom)
                if (outline) drawOutline(canvas, shape)
                drawStartMark(canvas, shape.a)
                canvas.restore()
            }
        }

        private fun drawOutline(canvas: Canvas, shape: DragShape) {
            val spec = shape.spec
            if (spec.stamped) {
                val viewport = page.viewport.value
                drawPageStroke(canvas, shapePreviewStroke(shape, viewport.scroll, viewport.zoom))
                return
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                strokeWidth = spec.strokeWidthPx
                color = spec.color
                style = Paint.Style.STROKE
                strokeJoin = Paint.Join.ROUND // as the stored stroke is drawn
                if (spec.darken) blendMode = BlendMode.DARKEN
            }
            when (shape.shape) {
                Shape.CIRCLE -> canvas.drawCircle(shape.a.x, shape.a.y, shape.radiusPx, paint)
                Shape.RECTANGLE ->
                    canvas.drawRect(shape.left, shape.top, shape.right, shape.bottom, paint)
            }
        }

        private fun drawStartMark(canvas: Canvas, at: Point2D) {
            val arm = shapeThresholds.markPx
            canvas.drawLine(at.x - arm, at.y, at.x + arm, at.y, startMarkPaint)
            canvas.drawLine(at.x, at.y - arm, at.x, at.y + arm, startMarkPaint)
        }
    }

    private val startMarkPaint = Paint().apply {
        color = Color.BLACK
        strokeWidth = 2f
    }

    /**
     * Draws the shape into the page, then shows the page over everything the gesture touched, out
     * of animation mode: that wipes the start mark and replaces the preview. The firmware's render
     * comes back only once that push has settled; coming back under it would lose it, and until
     * then the next shape needs no firmware ink anyway.
     */
    private fun commitShape(commit: ShapeCommit) {
        coroutineScope.launch(Dispatchers.Main.immediate) {
            var drawn = false
            CanvasEventBus.drawingInProgress.withLock {
                val shape = commit.drawn ?: return@withLock
                val viewport = page.viewport.value
                drawn = handleDraw(
                    drawCanvas.page,
                    commit.pageId,
                    history,
                    shape.spec.strokeWidth,
                    shape.spec.color,
                    shape.spec.pen,
                    shapeStrokePoints(shape, viewport.scroll, viewport.zoom),
                )
            }
            // While the lock was awaited the next shape may have started: the overlay is its own.
            val overlayIsOurs = !shapeGesture.isActive
            if (overlayIsOurs) rawDrawing.leaveFastRefresh()
            val area = commit.dirty.toRect()
            val pushed = drawCanvas.drawOverFirmware(area) { /* blit only */ }
            if (pushed == null) {
                // The pen went off during the gesture, or the push failed.
                drawCanvas.refreshUi(area)
                return@launch
            }
            if (drawn) rawDrawing.strokeDrawn(pushed.toScreenArea())
            if (overlayIsOurs) endOverlayAfter(DeviceCompat.postSettleMillis())
        }
    }

    /** The pen went down: in Shape mode a shape starts. Whatever an earlier gesture left, ends. */
    private fun beginShapeGesture(at: TouchPoint?) {
        overlayEnd?.cancel()
        overlayEnd = null
        // Its pen-up was lost (the pen was turned off under it).
        shapeGesture.abandon()?.let { drawCanvas.refreshUi(it.toRect()) }
        penDrawsShape = toolbarState.mode == Mode.Shape
        if (!penDrawsShape) {
            rawDrawing.endOverlay()
            return
        }
        shapeGesture.onPenDown(
            shape = toolbarState.shape,
            at = at?.toPoint2D(),
            pageId = page.currentPageId,
            pen = toolbarState.pen,
            strokeWidthPx = toolbarState.activePenSetting.strokeSize * page.zoom,
            strokeWidth = toolbarState.activePenSetting.strokeSize,
            color = toolbarState.activePenSetting.color,
        )
    }

    /**
     * Commits a rectified gesture: the straight line from A to B goes into the page bitmap, and the
     * area the band covered is noted as firmware ink rather than pushed again.
     *
     * The band already sits on the panel and `handleDraw` has put the line in the page bitmap, so a
     * refresh here would only cost the raw-drawing toggle and its settle — the microfreeze and the
     * toolbar blip that `refreshUi` used to cause on this path. See commit 939a593f.
     */
    internal fun commitRectifiedGesture(
        commit: RectifyCommit?,
        rawDrawing: RawDrawingController<Bitmap> = drawCanvas.rawDrawing,
    ) {
        if (commit == null) return
        val gesturePageId = commit.pageId
        coroutineScope.launch(Dispatchers.Main.immediate) {
            CanvasEventBus.drawingInProgress.withLock {
                if (gesturePageId != page.currentPageId) {
                    log.i("Rectified line made on page $gesturePageId dropped, another page is shown")
                    return@withLock
                }
                val viewport = page.viewport.value
                // The engine holds screen positions; the page stroke needs page coordinates.
                val line = transformToLine(
                    commit.a.toPageStrokePoint(viewport.scroll, viewport.zoom),
                    commit.b.toPageStrokePoint(viewport.scroll, viewport.zoom),
                )
                // Flat pressure at the level the band was stamped at, instead of transformToLine's
                // endpoint ramp, which fades in where the pen came down. Raw scale divided to [0, 1].
                    .map {
                        it.copy(
                            pressure = (commit.pressure / rawInputMaxPressure).coerceIn(0f, 1f),
                        )
                    }
                handleDraw(
                    drawCanvas.page,
                    gesturePageId,
                    history,
                    toolbarState.activePenSetting.strokeSize,
                    toolbarState.activePenSetting.color,
                    toolbarState.pen,
                    line
                )
            }
            commit.dirty?.let { rawDrawing.strokeDrawn(it.toRect().toScreenArea()) }
        }
    }

    private val inputCallback: RawInputCallback = object : RawInputCallback() {
        // Documentation: https://github.com/onyx-intl/OnyxAndroidDemo/blob/d3a1ffd3af231fe4de60a2a0da692c17cb35ce31/doc/Onyx-Pen-SDK.md#L40-L62
        // - pen : `onBeginRawDrawing()` -> `onRawDrawingTouchPointMoveReceived()` -> `onRawDrawingTouchPointListReceived()` -> `onEndRawDrawing()`
        // - erase :  `onBeginRawErasing()` -> `onRawErasingTouchPointMoveReceived()` -> `onRawErasingTouchPointListReceived()` -> `onEndRawErasing()`

        // Called on pen down event
        override fun onBeginRawDrawing(p0: Boolean, p1: TouchPoint?) {
            // A gesture whose pen-up was lost (the pen was turned off under it) ends here.
            rectifier.abandon()
            penDownPageId = page.currentPageId
            beginShapeGesture(p1)
            log.d("PEN DOWN EVENT: A = (${p1?.x}, ${p1?.y}), bool $p0")
            // A is copied into the engine as a Point2D: the SDK recycles the TouchPoint it hands
            // over, and pen-up reads A later still.
            rectifier.onPenDown(
                a = p1?.toPoint2D(),
                pageId = page.currentPageId,
                pen = toolbarState.pen,
                strokeWidthPx = toolbarState.activePenSetting.strokeSize * page.zoom,
                // The nib, unscaled, as handleDraw stores it in Stroke.size.
                strokeWidth = toolbarState.activePenSetting.strokeSize,
                color = toolbarState.activePenSetting.color,
            )
        }

        // Called on pen up event
        override fun onEndRawDrawing(p0: Boolean, p1: TouchPoint?) {
            log.d("PEN UP EVENT: B = (${p1?.x}, ${p1?.y}), bool $p0")
            shapeGesture.onPenUp()?.let { commitShape(it) }
            // The engine shows the committed line, has the firmware's live drawing restored and
            // disarms the dwell detector. Only the commit, which needs the page and the history,
            // happens here.
            val commit = rectifier.onPenUp(p1?.toPoint2D())
            if (commit != null) {
                // The gesture is spent either way, so the page id is taken now.
                commitRectifiedGesture(commit.copy(pageId = takeGesturePageId()))
            } else {
                takeGesturePageId()
            }
        }

        // Called as long as pen is down
        override fun onRawDrawingTouchPointMoveReceived(p0: TouchPoint?) {
//            log.d("PEN DOWN MOVE: = (${p0?.x}, ${p0?.y}), ${toolbarState.mode}")

            if (p0 == null) return;
            if (penDrawsShape) {
                shapeGesture.onMove(p0.toPoint2D())
                return
            }
            // Dwell detection, band bounds and the push throttle all live in the engine.
            rectifier.onMove(p0.toPoint2D(), canRectify = toolbarState.mode == Mode.Draw)
        }

        override fun onRawDrawingTouchPointListReceived(plist: TouchPointList) =
            onRawDrawingList(plist)


        // Handle button/eraser tip of the pen:
        override fun onBeginRawErasing(p0: Boolean, p1: TouchPoint?) {
            penDownPageId = page.currentPageId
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
            onRawErasingList(plist, takeGesturePageId())

        override fun onRawErasingTouchPointMoveReceived(p0: TouchPoint?) {
        }
    }

    /** This surface's Onyx pen; null without one. Declared after [inputCallback], which it uses. */
    val pen: TouchHelperPenDevice? = createTouchHelper()?.let { helper ->
        TouchHelperPenDevice(helper, drawCanvas, inputCallback) {
            val toolbarHeight = if (toolbarState.isToolbarOpen)
                convertDpToPixel(40.dp, drawCanvas.context).toInt() else 0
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
            // we need to change size according to zoom level before drawing on screen
            Mode.Draw, Mode.Shape -> {
                val scaledWidth = toolbarState.activePenSetting.strokeSize * page.zoom
                pen.setStroke(
                    penToStroke(toolbarState.pen), scaledWidth, toolbarState.activePenSetting.color
                )
                // Match the live square-pen nib angle to the dry render (+45°) so the calligraphy
                // stroke doesn't rotate on pen-up.
                if (toolbarState.pen == Pen.CALLIGRAPHY) {
                    pen.setCalligraphyAngle(angleDegrees = 45f, strokeWidth = scaledWidth)
                }
            }

            // The hand eraser's feedback: a grey marker for the pen eraser, a dashed line for the
            // lasso. (The side-button eraser draws the firmware's own track, see configurePen.)
            Mode.Erase -> when (toolbarState.eraser) {
                Eraser.PEN -> pen.setStroke(penToStroke(Pen.MARKER), 30f, Color.GRAY)
                Eraser.SELECT -> pen.setDashedStroke(width = 3f, color = Color.BLACK)
            }

            Mode.Select -> pen.setStroke(penToStroke(Pen.BALLPEN), 3f, Color.GRAY)
        }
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

    private fun onRawDrawingList(plist: TouchPointList) {
        // The shape is committed at pen-up, from the moves; these are the same points.
        if (penDrawsShape) return
        if (rectifyMode) {
            // onEndRawDrawing runs first, so this is unreachable in theory. Commit rather than let
            // the raw wobble through.
            log.w("Rectify gesture reached the drawing list, committing the band instead")
            val commit = rectifier.onPenUp(plist.points.lastOrNull()?.toPoint2D())
            if (commit != null) {
                commitRectifiedGesture(commit.copy(pageId = takeGesturePageId()))
            }
            return
        }
        val currentLastStrokeEndTime = lastStrokeEndTime
        lastStrokeEndTime = System.currentTimeMillis()
        val startTime = System.currentTimeMillis()
        val pageId = takeGesturePageId()

        when (toolbarState.mode) {
            Mode.Shape -> log.i("Stroke dropped: Shape mode was entered while it was drawn")
            Mode.Erase -> onRawErasingList(plist, pageId)
            Mode.Select -> {
                // On the main thread, as drawing is: selecting draws into the page's screen bitmap.
                coroutineScope.launch(Dispatchers.Main.immediate) {
                    CanvasEventBus.drawingInProgress.withLock {
                        if (pageId != page.currentPageId) {
                            log.i("Selection made on page $pageId dropped, another page is shown")
                            return@withLock
                        }
                        val viewport = page.viewport.value
                        val points =
                            copyInputToSimplePointF(plist.points, viewport.scroll, viewport.zoom)
                        handleSelect(
                            scope = coroutineScope,
                            page = drawCanvas.page,
                            viewModel = viewModel,
                            points = points
                        )
                    }
                    drawCanvas.refreshUi(trackArea(plist))
                }
            }

            Mode.Draw -> {
                coroutineScope.launch(Dispatchers.Main.immediate) {
                    var dropped = false
                    CanvasEventBus.drawingInProgress.withLock {
                        val lock = System.currentTimeMillis()
                        log.d("lock obtained in ${lock - startTime} ms")

                        if (pageId != page.currentPageId) {
                            dropped = true
                            return@withLock
                        }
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
                            handleDraw(
                                drawCanvas.page,
                                pageId,
                                history,
                                toolbarState.activePenSetting.strokeSize,
                                toolbarState.activePenSetting.color,
                                toolbarState.pen,
                                scaledPoints
                            )
                            val width =
                                (toolbarState.activePenSetting.strokeSize * viewport.zoom).toInt()
                            val strokeArea = trackArea(plist).apply { inset(-width, -width) }
                            rawDrawing.strokeDrawn(strokeArea.toScreenArea())
                        } else {
                            log.d("Erased by scribble, $erasedByScribbleDirtyRect")
                            // Union the scribble track (firmware screen coords) with the erased
                            // strokes' bounds so commitErase overwrites both in one pass while
                            // still frozen. Scribble is not drawn into the page bitmap — we only
                            // need the region to cover the firmware's live track.
                            val dirty = trackArea(plist).apply { union(erasedByScribbleDirtyRect) }
                            // Use areaErase=true for the longer 500ms settle (scribble is a large gesture).
                            rawDrawing.commitErase(dirty.toScreenArea(), areaErase = true)
                        }

                    }
                    if (dropped) {
                        // Made on a page no longer shown; only the firmware's ink is left to clear.
                        log.i("Stroke made on page $pageId dropped, another page is shown")
                        drawCanvas.refreshUi(trackArea(plist))
                    }
                }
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

    private fun onRawErasingList(plist: TouchPointList?, pageId: String) {
        if (plist == null) return
        val strokeArea = trackArea(plist)
        if (pageId != page.currentPageId) {
            // Made on a page no longer shown: only the eraser track is cleared.
            log.i("Erasing made on page $pageId dropped, another page is shown")
            rawDrawing.commitErase(
                strokeArea.toScreenArea(), areaErase = toolbarState.eraser == Eraser.SELECT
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
            dirty.toScreenArea(), areaErase = toolbarState.eraser == Eraser.SELECT
        )
    }

}