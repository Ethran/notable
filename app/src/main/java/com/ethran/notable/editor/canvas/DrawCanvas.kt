package com.ethran.notable.editor.canvas

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.SelectionController
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.ui.toolbar.TOOLBAR_HEIGHT
import com.ethran.notable.editor.utils.DeviceCompat
import com.ethran.notable.editor.utils.RawDrawingArea
import com.ethran.notable.editor.utils.onSurfaceChanged
import com.ethran.notable.editor.utils.onSurfaceInit
import com.ethran.notable.editor.utils.rawDrawingArea
import com.ethran.notable.ui.convertDpToPixel
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch


@SuppressLint("ViewConstructor") // we never execute constructor from XML
class DrawCanvas(
    context: Context,
    val coroutineScope: CoroutineScope,
    val viewModel: EditorViewModel,
    val page: PageView,
    val history: History,
    val selection: SelectionController,
) : SurfaceView(context) {
    private val log = ShipBook.getLogger("DrawCanvas")

    private var selectionOpenAtPenDown = false

    /**
     * A tap or stroke of the pen beside an open selection wasOpen it down when it ends. Returns whether the pen
     * does that. Goes before the stroke: if it is a lasso, the selection it opens has to stay.
     */
    @IgnorableReturnValue
    fun putDownSelectionByPen(event: MotionEvent): Boolean {
        val wasOpen = selectionOpenAtPenDown
        val byPen = isStylusOrEraser(event.getToolType(event.actionIndex)) // not a palm beside it
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> selectionOpenAtPenDown = byPen && selection.state.selection != null
            MotionEvent.ACTION_POINTER_DOWN -> if (byPen) selectionOpenAtPenDown = selection.state.selection != null
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> if (byPen) {
                if (wasOpen) selection.drop()
                selectionOpenAtPenDown = false
            }
            MotionEvent.ACTION_CANCEL -> selectionOpenAtPenDown = false
        }
        return wasOpen || selectionOpenAtPenDown
    }

    private fun isStylusOrEraser(toolType: Int): Boolean =
        toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER

    private fun hasAnyStylusPointer(event: MotionEvent): Boolean =
        (0 until event.pointerCount).any { index -> isStylusOrEraser(event.getToolType(index)) }

    // Overriding dispatchTouchEvent catches the event BEFORE it is routed
    // to onTouchEvent or sent down to nested Android components.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // 1. Accessibility & Clicks
        if (event.actionMasked == MotionEvent.ACTION_UP && !hasAnyStylusPointer(event)) {
            performClick()
        }

        // 2. Intercept at the highest level if a stylus is present
        if (hasAnyStylusPointer(event)) {
            // Block parent scrolling
            parent?.requestDisallowInterceptTouchEvent(true)
            // [AndroidPen] does it itself: a pen that comes after a palm isn't seen here.
            if (androidPen == null) putDownSelectionByPen(event)
            // The pen is off on a page that is only read: say why, or it would seem broken.
            // Not while a page loads, which takes only a moment.
            if (event.actionMasked == MotionEvent.ACTION_DOWN && page.pageReady) {
                val _ = history.refusesEdits()
            }

            // The strokes come from the SDK ([OnyxInputHandler]) or from [PenTouches].
            // Consume completely. This prevents Compose underneath from ever
            // seeing this event IF the stylus was the first thing to touch the screen.
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    @Suppress("RedundantOverride")
    override fun performClick(): Boolean {
        return super.performClick()
    }

    private val strokeCommitter = StrokeCommitter(this, page, viewModel, history, coroutineScope)

    val inputHandler =
        OnyxInputHandler(this, page, viewModel, strokeCommitter)

    private val pen: PenDevice =
        inputHandler.pen ?: AndroidPen(this, page, viewModel, strokeCommitter, coroutineScope)

    /** The pen, if it isn't an Onyx pen. */
    val androidPen: AndroidPen? = pen as? AndroidPen

    private val surfaceWriter = SurfaceWriter(this, page, viewModel)

    // The showing of the page last posted whole once loaded. The pen comes on only once the showing
    // up now is, never on a timer between its load and that post. Main thread.
    private var loadedShowingPosted: Long? = null

    /**
     * The only owner of this surface's content and, with an Onyx pen, of raw drawing. Without
     * one it only tells [AndroidPen] when the surface comes and goes.
     */
    val rawDrawing: RawDrawingController<Bitmap> = RawDrawingController(
        pen = pen,
        // Not for [AndroidPen]: its ink would be taken for the firmware's, and its strokes never posted.
        drawingWanted = { androidPen == null && penMayWrite },
        configurePen = inputHandler::configurePen,
        postToSurface = { area, preview, rough ->
            surfaceWriter.write(area?.toRect(), preview, rough).also { if (it && preview == null) pagePosted(area) }
        },
        pagePicture = surfaceWriter::pagePicture,
        timer = ScopeMainTimer(coroutineScope),
        postSettleMillis = DeviceCompat::postSettleMillis,
        eraseSettleMillis = DeviceCompat::eraseSettleMillis,
    )

    // The one rule for every pen.
    private val penMayWrite: Boolean
        get() = viewModel.toolbarState.value.isDrawing && !page.isReadOnly && loadedShowingPosted == page.currentShowing

    /** Whether [androidPen] may write now. */
    val androidPenMayWrite: Boolean get() = penMayWrite && rawDrawing.showsPage

    /** Where a pen may write now: on the sheet, but not under the toolbar. */
    fun writingArea(): RawDrawingArea {
        val toolbarHeight =
            if (viewModel.toolbarState.value.isToolbarOpen) convertDpToPixel(TOOLBAR_HEIGHT, context).toInt() else 0
        return rawDrawingArea(this, toolbarHeight, page.penArea)
    }

    private var surfaceSetupJob: Job? = null

    /** The surface or the toolbar changed: starts a new session of the pen, which shows the whole page. */
    fun updateActiveSurface() {
        // Takes at least 50ms on Note 4c, so bursts (toolbar change + surfaceCreated when the
        // editor opens) are coalesced: a newer request cancels one that has not started yet.
        log.i("Update editable surface")
        surfaceSetupJob?.cancel()
        surfaceSetupJob = coroutineScope.launch {
            // Before surfaceCreated there is nothing to set up (no surface, possibly zero size);
            // surfaceCreated calls this again once the surface exists.
            if (!holder.surface.isValid) {
                log.d("Surface not ready, skipping surface setup")
                return@launch
            }
            if (DeviceCompat.isOnyxDevice) onSurfaceInit(this@DrawCanvas)
            // Recreates the session over the area outside the toolbar and turns the pen back on
            // if it should draw; the pen style is armed in the same step.
            rawDrawing.rebuildSession()
        }
    }

    private val observers = CanvasObserverRegistry(
        coroutineScope, this, page, viewModel, inputHandler
    )

    fun registerObservers() = observers.registerAll()

    // [area] of the page (null: all of it) is on the panel now.
    private fun pagePosted(area: ScreenArea?) {
        if (area == null && page.pageReady) loadedShowingPosted = page.currentShowing
        androidPen?.pagePosted(area?.toRect())
    }

    /**
     * Shows [dirtyRect] of the page (screen coordinates; null: all of it) on this surface, from any
     * thread, as soon as the page owns the surface ([RawDrawingController.showPage]). Only the
     * page's surface: the Compose UI (toolbar, menus) is not touched.
     */
    fun refreshUi(dirtyRect: Rect?) {
        log.d("refreshUi: scroll: ${page.scroll}, zoom: ${page.zoom}")
        val area = dirtyRect?.toScreenArea()
        post { rawDrawing.showPage(area) }
    }

    /** [refreshUi] of the whole page, unless it is shown already ([RawDrawingController.showPageIfChanged]). */
    fun refreshUiIfChanged() {
        log.d("refreshUiIfChanged: scroll: ${page.scroll}, zoom: ${page.zoom}")
        post { rawDrawing.showPageIfChanged() }
    }

    /** [refreshUi] of the whole page, after the stroke being drawn (if any) is in the bitmap. */
    suspend fun refreshUiSuspend() {
        CanvasEventBus.waitForDrawing()
        refreshUi(null)
    }

    /**
     * Shows what an undo or redo changed in [area] (screen coordinates), after the stroke being
     * drawn (if any). The same way as an erase: it mostly takes ink away.
     */
    suspend fun showHistoryArea(area: Rect) {
        CanvasEventBus.waitForDrawing()
        val inView = Rect(area)
        if (!inView.intersect(0, 0, page.viewWidth, page.viewHeight)) return // scrolled out of view
        post { rawDrawing.commitErase(inView.toScreenArea(), byPen = false) }
    }

    /**
     * Registered once, for the life of the view: Android destroys the surface when the app goes to
     * the background and creates it again on this same view when it comes back.
     */
    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            log.i("surface created $holder")
            // A new session over the surface: it shows the whole page, then the pen comes on.
            updateActiveSurface()
        }

        override fun surfaceChanged(
            holder: SurfaceHolder, format: Int, width: Int, height: Int
        ) {
            // Only act if actual dimensions changed
            if (page.viewWidth == width && page.viewHeight == height) return

            log.v("Surface dimension changed!")

            // Update page dimensions, redraw and refresh
            page.updateDimensions(width, height)
            updateActiveSurface()
            if (DeviceCompat.isOnyxDevice) onSurfaceChanged(this@DrawCanvas)
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            log.i("surface destroyed ${this@DrawCanvas.hashCode()}")
            // Closes the session of this canvas's own pen; surfaceCreated reopens it.
            loadedShowingPosted = null // the next surface has nothing on it
            rawDrawing.closeSession()
        }
    }

    init {
        holder.setFormat(PixelFormat.RGBX_8888)
        holder.addCallback(surfaceCallback)
    }
}
