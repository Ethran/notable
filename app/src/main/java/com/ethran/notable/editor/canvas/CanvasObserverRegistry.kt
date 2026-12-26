package com.ethran.notable.editor.canvas

import android.graphics.Bitmap
import android.graphics.Rect
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.utils.ImageHandler
import com.ethran.notable.editor.utils.cleanAllStrokes
import com.ethran.notable.editor.utils.refreshScreenRegion
import com.ethran.notable.io.ThumbnailQueueEntryPoint
import dagger.hilt.EntryPoints
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource



class CanvasObserverRegistry(
    private val coroutineScope: CoroutineScope,
    private val drawCanvas: DrawCanvas,
    private val page: PageView,
    private val viewModel: EditorViewModel,
    private val history: History,
    private val inputHandler: OnyxInputHandler,
) {
    private val log = ShipBook.getLogger("CanvasObservers")
    private val pageDataManager = page.pageDataManager

    private var registered = false

    // All observers launch on this scope (a child of the supplied Compose scope) instead of
    // directly on coroutineScope, so they can be cancelled as a group. The supplied Compose
    // scope is long-lived and shared, so observers launched on it directly would outlive a
    // recreated DrawCanvas and keep collecting — duplicating every refresh.
    private val observerJob = SupervisorJob(coroutineScope.coroutineContext[Job])
    private val observerScope = CoroutineScope(coroutineScope.coroutineContext + observerJob)

    companion object {
        // The observer job of the currently active registry. A newly registering registry
        // cancels the previous one, guaranteeing exactly one live observer set even if an old
        // DrawCanvas instance leaked.
        private var activeObserverJob: Job? = null

        // How long the pen's area on the screen stays put before the pen session follows.
        private val PEN_AREA_SETTLE = 150.milliseconds

        // How long a QuickNav preview waits for the chosen page before it ends anyway. A page
        // shows within a few hundred ms; this only covers a page change that never came.
        private val HANDOVER_TIMEOUT = 3.seconds
    }

    fun registerAll() {
        // Guard against double registration on the same instance.
        if (registered) {
            log.w("registerAll called twice — observers already registered, skipping")
            return
        }
        registered = true
        // Cancel observers from any prior (possibly leaked) registry so refreshes aren't doubled.
        activeObserverJob?.cancel()
        activeObserverJob = observerJob
        // NOTE: Be careful with the dispatchers, choose them wisely.

        ImageHandler(drawCanvas.context, page, viewModel, drawCanvas.selection, coroutineScope).observeImageUri()

        observeRefreshUiImmediately()
        observeForceUpdate()
        observeRefreshUi()
        observeResume()
        observeZoom()
        observeClearPage()
        observeRestartAfterConfChange()
        observeReloadFromDb()
        observePenChanges()
        observeIsDrawing()
        observeToolbar()
        observeMode()
        observeQuickNav()
        observeScrubEnd()
    }

    // Last bitmap and viewport actually pushed by an immediate refresh. Used to drop redundant
    // refreshes — see observeRefreshUiImmediately.
    private var lastImmediate: Pair<Bitmap, PageViewport>? = null

    private fun observeRefreshUiImmediately() {
        observerScope.launch(Dispatchers.Main) {
            // conflate() collapses any backlog that builds while a refresh is mid-flight.
            CanvasEventBus.refreshUiImmediately.conflate().collect {
                // Dedup by content: the collector drains in bursts on Main, so several scroll
                // steps that settled to the same scroll get drained back-to-back. Pushing the
                // identical bitmap to the EPD (and freezing the screen) again is wasted work, so
                // skip when the bitmap and the viewport are unchanged; two pages at the same
                // viewport differ only in their bitmap. Select mode is exempt: page-cut drag
                // changes content without moving scroll.
                val shown = page.windowedBitmap to page.viewport.value
                val inSelect = viewModel.toolbarState.value.mode == Mode.Select
                if (!inSelect && shown == lastImmediate) {
                    log.v("Refreshing UI! skipped — unchanged ($shown)")
                    return@collect
                }
                lastImmediate = shown
                log.v("Refreshing UI!")
                drawCanvas.refreshUi(null)
            }
        }
    }

    private fun observeForceUpdate() {
        observerScope.launch(Dispatchers.Main) {
            CanvasEventBus.forceUpdate.collect {
                // Draws the page shown again (a background changed, the view resized) and shows it;
                // before its data is in, its load does.
                log.v("Force update, strokes to draw: ${page.strokes.size}")
                if (page.redrawIfLoaded()) launch(Dispatchers.Default) { drawCanvas.refreshUiSuspend() }
            }
        }
    }

    private fun observeRefreshUi() {
        observerScope.launch(Dispatchers.Default) {
            CanvasEventBus.refreshUi.collect {
                log.v("Refreshing UI!")
                drawCanvas.refreshUiSuspend()
            }
        }
    }

    /**
     * Redraws after a resume (wake-up, return from another app) or a focus regain (a popup, dialog
     * or another window closed): the panel may show something else by then.
     */
    private fun observeResume() {
        observerScope.launch {
            CanvasEventBus.isResumed.drop(1).collect { resumed ->
                log.v("App resumed: $resumed")
                if (resumed) redrawIfPenStaysOff()
            }
        }
        observerScope.launch {
            CanvasEventBus.hasWindowFocus.drop(1).collect { hasFocus ->
                log.v("Window focus: $hasFocus")
                if (hasFocus) redrawIfPenStaysOff()
            }
        }
    }

    /**
     * If `isDrawing` changes, the controller shows the whole page
     * ([RawDrawingController.drawingConditionsChanged]), so drawing it here too would be a second
     * full-page draw. If it stays off (a popup open across a wake-up, a selection), nothing else
     * draws it. The ViewModel mirrors resume and focus inline on Main,
     * before this observer runs, so `isDrawing` is already current here.
     */
    private fun redrawIfPenStaysOff() {
        if (viewModel.toolbarState.value.isDrawing) return
        drawCanvas.refreshUi(null)
    }

    @OptIn(FlowPreview::class)
    private fun observeZoom() {
        observerScope.launch {
            page.viewport.map { it.zoom }.distinctUntilChanged().drop(1).collect { zoom ->
                log.v("zoom level change: $zoom")
                inputHandler.updatePenAndStroke()
            }
        }
        // Where the pen works (the sheet, unless writing beside it is on) follows the viewport and
        // the shown page's sheet, so the session is rebuilt over the new area when it changes. Once
        // it has settled: a pan or pinch changes it at every step, and a rebuild takes tens of
        // milliseconds. In a strip nearly every scroll changes it, and a rebuild posts the page once
        // more: there it only moves as the pen comes back on ([PenDevice.updateArea]).
        observerScope.launch {
            page.penAreas.drop(1).debounce(PEN_AREA_SETTLE).collect { area ->
                if (page.showsStrip) return@collect
                log.v("pen area now at $area on the screen")
                inputHandler.updateActiveSurface()
            }
        }
    }

    private fun observeClearPage() {
        observerScope.launch {
            CanvasEventBus.clearPageSignal.collect {
                log.v("Clear page signal!")
                val _ = cleanAllStrokes(page, history) // the whole screen refreshes next
                drawCanvas.refreshUiSuspend()
            }
        }
    }

    private fun observeRestartAfterConfChange() {
        observerScope.launch {
            CanvasEventBus.reinitSignal.collect {
                log.v("Configuration changed!")
                drawCanvas.attachRenderer()
                drawCanvas.refreshUi(null)
            }
        }
    }

    private fun observeReloadFromDb() {
        observerScope.launch {
            CanvasEventBus.reloadFromDb.collect {
                if (page.refreshCurrentPage()) drawCanvas.refreshUiSuspend()
            }
        }
    }

    private fun observePenChanges() {
        // On Main, like every other caller of updatePenAndStroke: the pen style setters must not
        // run from two threads at once.
        observerScope.launch {
            viewModel.toolbarState
                // Preset id, not just the base pen type: switching between two ballpen
                // presets changes color/size without changing `pen`.
                .map { it.pen to it.penPresetId }
                .distinctUntilChanged()
                .collect { pen ->
                    log.v("pen change: $pen")
                    inputHandler.updatePenAndStroke()
                }
        }
        observerScope.launch {
            viewModel.toolbarState
                .map { it.penSettings }
                .distinctUntilChanged()
                .drop(1)
                .collect { penSettings ->
                    log.v("pen settings change: $penSettings")
                    inputHandler.updatePenAndStroke()
                    drawCanvas.refreshUiSuspend()
                }
        }
        observerScope.launch {
            viewModel.toolbarState
                .map { it.eraser }
                .distinctUntilChanged()
                .drop(1)
                .collect { eraser ->
                    log.v("eraser change: $eraser")
                    // The side-button eraser's track and the hand eraser's style both follow it.
                    inputHandler.configurePen()
                    drawCanvas.refreshUiSuspend()
                }
        }
    }

    private fun observeIsDrawing() {
        observerScope.launch {
            viewModel.toolbarState
                .map { it.isDrawing }
                .distinctUntilChanged()
                // Applied at registration too (one whole-page write).
                .collect {
                    val state = viewModel.toolbarState.value
                    log.d(
                        "Update is drawing: ${state.isDrawing} (resumed=${state.isResumed}, " +
                            "focus=${state.hasWindowFocus}, menu=${state.isMenuOpen}, " +
                            "eraserMenu=${state.isEraserMenuOpen}, " +
                            "lassoMenu=${state.isLassoMenuOpen}, fitMenu=${state.isFitModeMenuOpen}, " +
                            "penMenu=${state.penMenuPresetId}, " +
                            "background=${state.isBackgroundSelectorModalOpen}, " +
                            "quickNav=${state.isQuickNavOpen}, selection=${state.isSelectionActive}, " +
                            "selectionGesture=${state.isSelectionGestureActive})"
                    )
                    drawCanvas.rawDrawing.drawingConditionsChanged()
                }
        }
        // Through the same two hops as a refresh (this collector, then the view's queue), so the
        // controller gets it in order with the refreshes of the steps around it: the pen is off
        // before a step is posted, and no step's refresh is posted after the settled page.
        observerScope.launch(Dispatchers.Main) {
            CanvasEventBus.pageMoving.collect { moving -> drawCanvas.post { drawCanvas.rawDrawing.pageMoving(moving) } }
        }
    }

    private fun observeToolbar() {
        observerScope.launch {
            viewModel.toolbarState
                .map { it.isToolbarOpen }
                .distinctUntilChanged()
                .drop(1)
                .collect { isToolbarOpen ->
                    log.v("istoolbaropen change: $isToolbarOpen")
                    // The session is rebuilt over the new area: it shows the page and arms the pen.
                    inputHandler.updateActiveSurface()
                }
        }
    }

    private fun observeMode() {
        observerScope.launch {
            viewModel.toolbarState
                .map { it.mode }
                .distinctUntilChanged()
                .drop(1)
                .collect { mode ->
                    log.v("mode change: $mode")
                    inputHandler.updatePenAndStroke()
                    drawCanvas.refreshUiSuspend()
                }
        }
    }

    @OptIn(FlowPreview::class)
    private fun observeQuickNav() {
        observerScope.launch(Dispatchers.Main) {
            viewModel.toolbarState.map { it.isQuickNavOpen }.distinctUntilChanged()
                .collect { isOpen -> if (isOpen) page.onQuickNavOpened() }
        }
        observerScope.launch {
            CanvasEventBus.quickNav.previews.debounce(50.milliseconds).collectLatest { request ->
                val (scrub, pageId) = request
                // The preview belongs to the scrub it was asked for in; dropped once that is over.
                if (!CanvasEventBus.quickNav.isCurrent(scrub)) return@collectLatest
                // Back on the page shown: this scrub's preview, or one an earlier scrub kept up
                // while its page opens, gives way to the page itself.
                if (isPageShown(pageId)) {
                    log.d("QuickNav scrub $scrub is on the page shown, $pageId")
                    endPreview(scrub)
                    return@collectLatest
                }
                // What the page opens with, so letting go on it changes nothing on the screen. Drawn
                // again each time the page's thumbnail changes while the scrub stays on it: a page
                // without a current one has it rendered, ahead of other pages, and shows it.
                val queue = EntryPoints.get(drawCanvas.context.applicationContext, ThumbnailQueueEntryPoint::class.java)
                    .thumbnailQueue()
                queue.requestForeground(pageId)
                val thumbnails = queue.thumbnail(pageId)
                combine(thumbnails, CanvasEventBus.quickNav.active) { _, active -> active == scrub }
                    .takeWhile { it }
                    .collect {
                        val preview = withContext(Dispatchers.IO) { page.firstBitmap(pageId) }
                        log.d("QuickNav preview: scrub=$scrub, page=$pageId, bitmap=${preview.hashCode()}")
                        showPreview(request, preview)
                    }
            }
        }
    }

    /**
     * Whether picking [pageId] changes nothing: it is the page shown. In a strip the current page is
     * only the one in focus. It is previewed, and gone to, like any other.
     */
    private fun isPageShown(pageId: String) = pageId == page.currentPageId && !page.showsStrip

    /**
     * Shows [preview] for [request] over the whole surface until its scrub ends ([endPreview]).
     * Dropped if, by the time it reaches the main thread, the scrub is over or the finger has moved
     * on to another page.
     */
    private fun showPreview(request: PreviewRequest, preview: Bitmap) {
        drawCanvas.post {
            if (!CanvasEventBus.quickNav.isLatest(request)) {
                log.d("QuickNav preview of $request dropped: not the last one asked for")
                return@post
            }
            if (drawCanvas.rawDrawing.showPreview(request.scrub, request.pageId, preview)) refreshWholeScreen()
        }
    }

    /**
     * The preview of QuickNav [scrub], or of an earlier scrub (if it still owns the surface), gives
     * way to the whole page: the scrub ended, or is on the page shown. Once the controller accepts
     * the end, a full panel refresh is requested, whether or not the page post succeeded (a retry
     * posts it later).
     */
    private fun endPreview(scrub: Int) {
        drawCanvas.post {
            if (drawCanvas.rawDrawing.endPreview(scrub)) refreshWholeScreen()
        }
    }

    private fun refreshWholeScreen() =
        refreshScreenRegion(drawCanvas, Rect(0, 0, page.viewWidth, page.viewHeight))

    /**
     * A scrub's end ends its preview. A preview posted of the page chosen stays until the view
     * swaps in the page of the scrub's request, or of a later one ([PageView.shownRequests]), or
     * the time limit passes: the preview is what the page opens with ([PageView.firstBitmap]), so
     * the screen never goes back to the page left.
     */
    private fun observeScrubEnd() {
        observerScope.launch(Dispatchers.Main) {
            CanvasEventBus.quickNav.ends.collect { (scrub, chosen) ->
                if (chosen == null || isPageShown(chosen.pageId) ||
                    !drawCanvas.rawDrawing.retainPreview(scrub, chosen.pageId)
                ) {
                    log.d("Scrub $scrub ended")
                    endPreview(scrub)
                    return@collect
                }
                log.d("Scrub $scrub ended on page ${chosen.pageId}: its preview stays until request ${chosen.number} is shown")
                launch {
                    // The time limit only keeps a lost page change from keeping the pen off.
                    val start = TimeSource.Monotonic.markNow()
                    val shown = withTimeoutOrNull(HANDOVER_TIMEOUT) {
                        page.shownRequests.first { it >= chosen.number }
                    }
                    if (shown == null) log.w("Scrub $scrub: request ${chosen.number} not shown in time, preview ended")
                    else log.d("Scrub $scrub: preview ended after ${start.elapsedNow()}, request $shown shown")
                    endPreview(scrub)
                }
            }
        }
    }


}
