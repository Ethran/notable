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
import com.ethran.notable.editor.drawing.OpenGLRenderer
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.utils.DeviceCompat
import com.ethran.notable.editor.utils.onSurfaceChanged
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope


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
     * A tap or stroke of the pen beside an open selection only puts it down; the next one writes. Returns whether
     * [event] is part of such a stroke.
     */
    private fun consumePutDown(event: MotionEvent): Boolean {
        val action = event.actionMasked
        // Checked before the stroke: if it is a lasso, the selection it opens has to stay.
        if (action == MotionEvent.ACTION_DOWN) selectionOpenAtPenDown = selection.state.selection != null
        val putsDown = selectionOpenAtPenDown
        if (putsDown && action == MotionEvent.ACTION_UP) selection.drop()
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) selectionOpenAtPenDown = false
        return putsDown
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
            if (consumePutDown(event)) return true
            // The pen is off then, and would leave no ink without a word.
            if (event.actionMasked == MotionEvent.ACTION_DOWN && !page.pageReady) viewModel.showNotReady(page.isOverview)

            // With an Onyx pen the firmware renders pen and eraser strokes; without one (another
            // device, or TouchHelper failed to start) the OpenGL front-buffer renderer does.
            if (inputHandler.pen == null) {
                glRenderer.onTouchListener.onTouch(this, event)
            }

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

    var glRenderer = OpenGLRenderer(this)
        private set

    val inputHandler =
        OnyxInputHandler(this, page, viewModel, history, coroutineScope)

    private val surfaceWriter = SurfaceWriter(this, page, viewModel)

    // The showing of the page last posted whole once loaded. The pen comes on only once the showing
    // up now is, never on a timer between its load and that post. Main thread.
    private var loadedShowingPosted: Long? = null

    /**
     * The only owner of this surface's content and, with an Onyx pen, of raw drawing. Without
     * one it drives [NoPenDevice] under the same surface rules.
     */
    val rawDrawing: RawDrawingController<Bitmap> = RawDrawingController(
        pen = inputHandler.pen ?: NoPenDevice,
        drawingWanted = {
            inputHandler.pen != null && viewModel.toolbarState.value.isDrawing &&
                page.pageReady && loadedShowingPosted == page.currentShowing
        },
        configurePen = inputHandler::configurePen,
        postToSurface = { area, preview, rough ->
            surfaceWriter.write(area?.toRect(), preview, rough).also { if (it && preview == null) pagePosted(area) }
        },
        pagePicture = surfaceWriter::pagePicture,
        timer = ScopeMainTimer(coroutineScope),
        postSettleMillis = DeviceCompat::postSettleMillis,
        eraseSettleMillis = DeviceCompat::eraseSettleMillis,
    )

    private val observers = CanvasObserverRegistry(
        coroutineScope, this, page, viewModel, history, inputHandler
    )

    fun registerObservers() = observers.registerAll()

    // [area] of the page (null: all of it) is on the panel now. A strip is ready again only once the
    // page scrolled into it has loaded, and is posted anew then.
    private fun pagePosted(area: ScreenArea?) {
        if (!page.pageReady) loadedShowingPosted = null
        else if (area == null) loadedShowingPosted = page.currentShowing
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
            inputHandler.updateActiveSurface()
        }

        override fun surfaceChanged(
            holder: SurfaceHolder, format: Int, width: Int, height: Int
        ) {
            // Only act if actual dimensions changed
            if (page.viewWidth == width && page.viewHeight == height) return

            log.v("Surface dimension changed!")

            // Update page dimensions, redraw and refresh
            page.updateDimensions(width, height)
            inputHandler.updateActiveSurface()
            onSurfaceChanged(this@DrawCanvas)
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            log.i("surface destroyed ${this@DrawCanvas.hashCode()}")
            // Closes the session of this canvas's own TouchHelper; surfaceCreated reopens it.
            loadedShowingPosted = null // the next surface has nothing on it
            rawDrawing.closeSession()
        }
    }

    init {
        holder.setFormat(PixelFormat.RGBX_8888)
        holder.addCallback(surfaceCallback)
    }

    /**
     * (Re)creates the OpenGL front-buffer renderer on this view, releasing the previous one: when
     * the view is created, and after the activity restarts.
     */
    fun attachRenderer() {
        log.i("Attaching the OpenGL renderer")
        glRenderer.release()
        glRenderer = OpenGLRenderer(this)
        glRenderer.attachSurfaceView(this)
    }
}
