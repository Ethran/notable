package com.ethran.notable.editor.canvas

import android.graphics.Bitmap
import androidx.compose.runtime.snapshotFlow
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.utils.EpdRefreshArbiter
import com.ethran.notable.editor.utils.ImageHandler
import com.ethran.notable.editor.utils.cleanAllStrokes
import com.ethran.notable.editor.utils.refreshScreen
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

        ImageHandler(drawCanvas.context, page, viewModel, coroutineScope).observeImageUri()

        observeForceUpdate()
        observePageReadiness()
        observeFastRefresh()
        observePageCut()
        observeZoom()
        observeClearPage()
        observeRestartAfterConfChange()
        observeReloadFromDb()
        observePenChanges()
        observeToolbarState()
        observeToolbar()
        observeMode()
        observeQuickNav()
        observeScrubEnd()
    }

    private fun observeForceUpdate() {
        observerScope.launch(Dispatchers.Main) {
            CanvasEventBus.forceUpdate.collect {
                // Before the page's data is in, its load draws it.
                log.v("Force update, strokes to draw: ${page.strokes.size}")
                page.redrawIfLoaded()
            }
        }
    }

    /** The pen is off until the page shown is loaded ([PageView.pageReady]), and while it moves. */
    private fun observePageReadiness() {
        observerScope.launch {
            page.pageReadiness.combine(CanvasEventBus.pageMoving) { ready, moving -> ready && !moving }
                .distinctUntilChanged()
                .collect { drawCanvas.rawDrawing.drawingWantedChanged() }
        }
    }

    /**
     * What was shown with fast refresh on is rough, so the page is posted once more when it ends. The
     * pen waits for that: once it touches the screen, only ink gets through, and the page stays rough.
     */
    private fun observeFastRefresh() {
        observerScope.launch {
            EpdRefreshArbiter.isFast.drop(1).collect { isFast ->
                if (isFast) drawCanvas.rawDrawing.drawingWantedChanged()
                else drawCanvas.rawDrawing.pageChanged(null)
            }
        }
    }

    /**
     * The page-cut line is not in the page: the surface gets it with each post ([SurfaceWriter]), so
     * the page is posted when the line comes, moves or goes.
     */
    private fun observePageCut() {
        observerScope.launch {
            val cuts = snapshotFlow { viewModel.selectionState.firstPageCut }
            viewModel.toolbarState.combine(cuts) { state, cut -> cut.takeIf { state.mode == Mode.Select } }
                .distinctUntilChanged()
                .drop(1)
                .collect { drawCanvas.rawDrawing.pageChanged(null) }
        }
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
        // milliseconds.
        observerScope.launch {
            page.penAreas.drop(1).debounce(PEN_AREA_SETTLE).collect { area ->
                    log.v("pen area now at $area on the screen")
                    inputHandler.updateActiveSurface()
                }
        }
    }

    private fun observeClearPage() {
        observerScope.launch {
            CanvasEventBus.clearPageSignal.collect {
                log.v("Clear page signal!")
                val _ = cleanAllStrokes(page, history) // the page reports what to show
            }
        }
    }

    private fun observeRestartAfterConfChange() {
        observerScope.launch {
            CanvasEventBus.reinitSignal.collect {
                log.v("Configuration changed!")
                drawCanvas.attachRenderer()
            }
        }
    }

    private fun observeReloadFromDb() {
        observerScope.launch {
            CanvasEventBus.reloadFromDb.collect { page.refreshCurrentPage() }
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
                }
        }
    }

    private fun observeToolbarState() {
        // Whatever changes in it shows in the toolbar or in a menu, and may turn the pen on or off.
        observerScope.launch {
            viewModel.toolbarState.collect { drawCanvas.rawDrawing.uiChanged() }
        }
        observerScope.launch {
            viewModel.toolbarState
                .map { it.isDrawing }
                .distinctUntilChanged()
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
                }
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
                }
        }
    }

    @OptIn(FlowPreview::class)
    private fun observeQuickNav() {
        observerScope.launch {
            CanvasEventBus.quickNav.previews.debounce(50.milliseconds).collectLatest { request ->
                val (scrub, pageId) = request
                // The preview belongs to the scrub it was asked for in; dropped once that is over.
                if (!CanvasEventBus.quickNav.isCurrent(scrub)) return@collectLatest
                // Back on the page shown: this scrub's preview, or one an earlier scrub kept up
                // while its page opens, gives way to the page itself.
                if (pageId == page.currentPageId) {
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
            drawCanvas.rawDrawing.showPreview(request.scrub, request.pageId, preview)
        }
    }

    /**
     * The preview of QuickNav [scrub], or of an earlier scrub (if it still owns the surface), gives
     * way to the whole page: the scrub ended, or is on the page shown.
     */
    private fun endPreview(scrub: Int) {
        drawCanvas.post { val _ = drawCanvas.rawDrawing.endPreview(scrub) }
    }

    /** Ends the preview of a finished [scrub], then cleans the screen of the pages it went over. */
    private suspend fun finishPreview(scrub: Int) {
        if (drawCanvas.rawDrawing.endPreview(scrub)) refreshScreen()
    }

    /**
     * A scrub's end ends its preview. A preview posted of the page chosen stays until the view
     * swaps in the page of the scrub's request, or of a later one ([PageView.shownRequests]), or
     * the time limit passes: the preview is what the page opens with ([PageView.firstBitmap]), so
     * the screen never goes back to the page left.
     */
    private fun observeScrubEnd() {
        observerScope.launch(Dispatchers.Main) {
            CanvasEventBus.quickNav.ends.collect { (scrub, chosen) ->
                if (chosen == null || chosen.pageId == page.currentPageId ||
                    !drawCanvas.rawDrawing.retainPreview(scrub, chosen.pageId)
                ) {
                    log.d("Scrub $scrub ended")
                    launch { finishPreview(scrub) }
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
                    finishPreview(scrub)
                }
            }
        }
    }


}
