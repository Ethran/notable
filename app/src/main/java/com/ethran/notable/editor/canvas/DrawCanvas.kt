package com.ethran.notable.editor.canvas

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.drawing.OpenGLRenderer
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.utils.DeviceCompat
import com.ethran.notable.editor.utils.EpdRefreshArbiter
import com.ethran.notable.editor.utils.onSurfaceChanged
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope

/**
 * The region [DrawCanvas.drawOverFirmware] pushes for [dirty]: inflated by [inset], ordered, and
 * clipped to the [viewWidth] x [viewHeight] view. Null when nothing should be pushed, which covers
 * an empty [dirty] and a region that misses the view entirely.
 *
 * Split out of that method because the rest of it needs a `SurfaceHolder` and the EPD, while this
 * arithmetic is what decides whether a rectify band reaches the panel at all — a null here is what
 * tells the engine not to rectify.
 */
internal fun pushZoneFor(
    dirty: Rect,
    inset: Int,
    viewWidth: Int,
    viewHeight: Int,
): Rect? {
    if (dirty.isEmpty) return null
    val zone = Rect(dirty).apply { inset(-inset, -inset) }
    zone.sort()
    if (!zone.intersect(0, 0, viewWidth, viewHeight) || zone.isEmpty) return null
    return zone
}


@SuppressLint("ViewConstructor") // we never execute constructor from XML
class DrawCanvas(
    context: Context,
    val coroutineScope: CoroutineScope,
    val viewModel: EditorViewModel,
    val page: PageView,
    val history: History
) : SurfaceView(context) {
    private val log = ShipBook.getLogger("DrawCanvas")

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
        postToSurface = { area, preview, force ->
            surfaceWriter.write(area?.toRect(), preview, force).also { if (it && preview == null) pagePosted(area) }
        },
        timer = ScopeMainTimer(coroutineScope),
        postSettleMillis = DeviceCompat::postSettleMillis,
        eraseSettleMillis = DeviceCompat::eraseSettleMillis,
        holdFastRefresh = { EpdRefreshArbiter.acquire("rectify")::release },
    )

    private val observers = CanvasObserverRegistry(
        coroutineScope, this, page, viewModel, history, inputHandler
    )

    fun registerObservers() = observers.registerAll()

    // [area] of the page (null: all of it) is on the panel now.
    private fun pagePosted(area: ScreenArea?) {
        if (area == null && page.pageReady) loadedShowingPosted = page.currentShowing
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

    /** [refreshUi] of the whole page, after the stroke being drawn (if any) is in the bitmap. */
    suspend fun refreshUiSuspend() {
        CanvasEventBus.waitForDrawing()
        refreshUi(null)
    }

    /** Last region [drawOverFirmware] pushed to the panel, in screen coordinates. */
    private val pushedZone = Rect()

    /**
     * Draws [onCanvas] onto the surface during a pen gesture and returns the pushed area, inflated
     * by [inset] so the caller can wipe it next time; null when nothing was pushed, which is always
     * so outside [RawDrawingController.beginOverlay]. [dirty] is cleared by blitting the page bitmap
     * into it first.
     *
     * Each call is one EPD transaction, so callers must throttle it: never per pen-move point.
     */
    fun drawOverFirmware(dirty: Rect, inset: Int = 24, onCanvas: (Canvas) -> Unit): Rect? {
        val zone = pushZoneFor(dirty, inset, page.viewWidth, page.viewHeight) ?: return null
        val pushed = rawDrawing.pushOverlay {
            surfaceWriter.write(zone, bitmap = null, force = true, overlay = onCanvas)
        }
        if (!pushed) return null
        pushedZone.set(zone)
        return zone
    }

    /** Wipes what [drawOverFirmware] left on the panel. Call before the overlay ends. */
    fun clearOverFirmware() {
        val zone = Rect(pushedZone)
        pushedZone.setEmpty()
        if (zone.isEmpty) return
        drawOverFirmware(zone, inset = 0) { /* blit only */ }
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
