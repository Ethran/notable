package com.ethran.notable.editor

import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import com.ethran.notable.data.Ink
import com.ethran.notable.data.InkEdit
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.utils.divideStrokesFromCut
import com.ethran.notable.editor.utils.movedBy
import com.ethran.notable.editor.utils.refreshScreen
import com.ethran.notable.editor.utils.selectContentInRectangle
import com.ethran.notable.gestures.GestureActions
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** How long the fingers rest during a zoom before its preview is rendered properly. */
private const val PREVIEW_REFINE_DELAY_MS = 250L

class EditorControlTower(
    private val scope: CoroutineScope,
    val page: PageView,
    private var history: History,
    private val viewModel: EditorViewModel,
    clipboardStore: ClipboardStore,
) : GestureActions {
    val selection = SelectionController(scope, page, history, viewModel, clipboardStore)

    // Held by every change of the viewport: scrolls, transforms, fit and reset.
    private val viewportMutex = Mutex()
    private val logEditorControlTower = ShipBook.getLogger("EditorControlTower")
    private var changePageObserverJob: Job? = null

    /** Viewport work, kept in the order it was asked for. Each is for the page it was made on. */
    private sealed interface ViewportCommand {
        val pageId: String

        /** One input sample of transform [token]: a step of a scroll, a drag or a pinch. */
        data class Sample(override val pageId: String, val token: Int, val transform: ScreenTransform) :
            ViewportCommand

        /**
         * Transform or scroll [token] ended; a zoom near the fit or 100% snaps to it about
         * [snapPivotPx] (null: no snap).
         */
        data class Settle(override val pageId: String, val token: Int, val snapPivotPx: Offset?) :
            ViewportCommand
    }

    // Viewport commands not yet rendered, in order. Input appends to it and wakes the single
    // consumer ([startViewportWork]), which drains and renders it: a burst of input that comes
    // while a render runs is one render pass. Main thread only, as is all gesture input.
    private val pendingWork = mutableListOf<ViewportCommand>()
    private val workAdded = Channel<Unit>(Channel.CONFLATED)
    private var viewportWorkJob: Job? = null
    private var refineJob: Job? = null

    /** A transform not settled yet: the page it began on, and where it last zoomed about. */
    private class PendingTransform(val pageId: String) {
        var lastZoomPivotPx: Offset? = null
    }

    // Transforms begun and not settled yet, by token; the pen stays off while there is one. Main
    // thread only.
    private val transforms = mutableMapOf<Int, PendingTransform>()
    private var lastTransformToken = 0

    fun registerObservers() {
        startViewportWork()
        if (changePageObserverJob?.isActive == true) return

        changePageObserverJob = scope.launch {
            CanvasEventBus.changePage.collect { request ->
                logEditorControlTower.d("Change to page ${request.pageId}")

                // Switch to Main thread for Compose state mutations
                withContext(Dispatchers.Main) {
                    viewModel.changePage(request, inStrip = page.showsStrip)
                }
                // no need for this, we are listening for change of current page,
                // in EditorView
//                page.changePage(pageId)
                refreshScreen()
            }
        }
    }

    // TODO: remove it, change to proper solution
    fun unregisterObservers() {
        changePageObserverJob?.cancel()
        changePageObserverJob = null
        viewportWorkJob?.cancel()
        viewportWorkJob = null
        refineJob?.cancel()
        pendingWork.clear()
        // Nothing will settle them now; the pen must not stay off.
        if (transforms.isNotEmpty()) CanvasEventBus.pageMoving.tryEmit(false)
        transforms.clear()
    }

    override fun requestScroll(delta: Offset) {
        if (delta == Offset.Zero || !page.isTransformationAllowed) return
        viewModel.onViewportMoved()
        // A transform of one step, drawn on the same path, but posted as one edit: the pen is not
        // held off for it (a moving page's start and settle would post the page twice).
        val token = ++lastTransformToken
        val pageId = page.currentPageId
        // Together, so that one pass renders both.
        pendingWork += ViewportCommand.Sample(pageId, token, ScreenTransform(pan = delta))
        addWork(ViewportCommand.Settle(pageId, token, snapPivotPx = null))
    }

    private fun addWork(command: ViewportCommand) {
        pendingWork += command
        // A page that is settling must not hold up what comes after it.
        page.isInputWaiting = true
        workAdded.trySend(Unit)
    }

    override fun beginTransform(): Int {
        val token = ++lastTransformToken
        // The pen stays off from now until the last transform has settled (RawDrawingController.pageMoving).
        if (transforms.isEmpty()) CanvasEventBus.pageMoving.tryEmit(true)
        transforms[token] = PendingTransform(page.currentPageId)
        return token
    }

    override fun requestTransform(token: Int, pan: Offset, scaleFactor: Float, zoomPivotPx: Offset) {
        val transform = transforms[token] ?: return
        // A transform moves only the page or strip it began on: left meanwhile, the rest is dropped.
        if (!page.shows(transform.pageId) || !page.isTransformationAllowed) return
        val factor = if (isZoomAllowed()) scaleFactor else 1f
        if (pan == Offset.Zero && factor == 1f) return
        viewModel.onViewportMoved()
        if (factor != 1f) transform.lastZoomPivotPx = zoomPivotPx
        val sample = ViewportCommand.Sample(transform.pageId, token, ScreenTransform(pan, factor, zoomPivotPx))
        addWork(sample)
    }

    override fun settleTransform(token: Int) {
        val transform = transforms[token] ?: return
        val settle = ViewportCommand.Settle(transform.pageId, token, transform.lastZoomPivotPx)
        addWork(settle)
    }

    private fun isPageCutOpen(): Boolean =
        viewModel.toolbarState.value.mode == Mode.Select && viewModel.selectionState.firstPageCut != null

    // An open page cut is moved by the fingers, not zoomed. A selection lies on its page and zooms with it.
    private fun isZoomAllowed(): Boolean = viewModel.selectionState.firstPageCut == null

    /**
     * Single consumer that drains [pendingWork] and renders it, in order. Draining atomically
     * empties the queue, so input that arrives while a render is in flight is picked up on the next
     * pass. Work for a page no longer shown changes nothing.
     */
    private fun startViewportWork() {
        if (viewportWorkJob?.isActive == true) return
        viewportWorkJob = scope.launch(Dispatchers.Main.immediate) {
            for (wake in workAdded) {
                val commands = pendingWork.toList().also { pendingWork.clear() }
                if (commands.isEmpty()) continue
                // New input: the fingers are not resting, a pending render would only slow them.
                refineJob?.cancel()
                // All are shown after this, so a pause that follows may wait for its background and images again.
                val settled = viewportMutex.withLock {
                    render(commands).also { settled ->
                        page.isInputWaiting = pendingWork.isNotEmpty()
                        val atRest = pendingWork.isEmpty() && settled.containsAll(transforms.keys)
                        if (atRest) page.focusAtCentre()
                    }
                }
                // Once the last transform has settled, the controller posts the page itself.
                if (!releaseTransforms(settled)) CanvasEventBus.refreshUiImmediately.emit(Unit)
                (commands.last() as? ViewportCommand.Sample)?.let { refineWhenResting(it) }
                if (transforms.isEmpty() && pendingWork.isEmpty()) selection.redrawPictureForZoom()
            }
        }
    }

    /**
     * Renders the preview of [sample]'s transform once no input has come for
     * [PREVIEW_REFINE_DELAY_MS]: what the zoom exposed shows while the fingers rest, and nothing
     * is rendered while they move.
     */
    private fun refineWhenResting(sample: ViewportCommand.Sample) {
        refineJob = scope.launch(Dispatchers.Main.immediate) {
            delay(PREVIEW_REFINE_DELAY_MS)
            // Before the lock, so that new input, which cancels this, doesn't wait for what it is reading.
            page.prepareRefine(sample.pageId)
            // Only a zoom has a preview; a scroll or a drag was drawn as it went.
            if (viewportMutex.withLock { page.refinePreview(sample.pageId) })
                CanvasEventBus.refreshUiImmediately.emit(Unit)
        }
    }

    /**
     * Renders [commands] in order: adjacent samples of a transform as one step, a transform's last
     * samples together with its settle. Returns the tokens of the transforms settled.
     */
    private suspend fun render(commands: List<ViewportCommand>): List<Int> {
        // First, so whether zooming is allowed is read after it: a lasso finished meanwhile may open
        // a page cut. No stroke starts while the page moves, the pen is off.
        page.waitForDrawingWithSnack()
        val settled = mutableListOf<Int>()
        var i = 0
        while (i < commands.size) {
            when (val command = commands[i]) {
                is ViewportCommand.Sample -> {
                    val samples = mutableListOf<ScreenTransform>()
                    while (i < commands.size) {
                        val next = commands[i] as? ViewportCommand.Sample ?: break
                        if (next.token != command.token) break
                        samples += next.transform.let { if (isZoomAllowed()) it else it.copy(scaleFactor = 1f) }
                        i++
                    }
                    // Over an open page cut the pans move the cut, not the view.
                    if (movedOpenPageCut(command.pageId, samples)) samples.clear()
                    val settle = commands.getOrNull(i) as? ViewportCommand.Settle
                    if (settle?.token == command.token) {
                        renderSettle(settle, samples, isLast = i == commands.lastIndex)
                        settled += settle.token
                        i++
                    } else if (samples.isNotEmpty()) {
                        page.previewTransform(command.pageId, samples)
                    }
                }

                is ViewportCommand.Settle -> {
                    renderSettle(command, emptyList(), isLast = i == commands.lastIndex)
                    settled += command.token
                    i++
                }
            }
        }
        return settled
    }

    /**
     * With a page cut open, moves it by [samples]' pans, which are then not the view's (zooming is
     * not allowed over it). Returns whether it did. Dropped if queued on a page left: the cut
     * belongs to that page.
     */
    private fun movedOpenPageCut(pageId: String, samples: List<ScreenTransform>): Boolean {
        if (!isPageCutOpen()) return false
        val pan = samples.fold(Offset.Zero) { sum, sample -> sum + sample.pan }
        // No move (a pinch's samples, their zoom dropped) leaves the cut open, uncommitted.
        if (page.shows(pageId) && pan != Offset.Zero) onOpenPageCut(pan / page.zoom)
        return true
    }

    /**
     * Settles a transform. What came after it must not wait for its background and images, be it drained with it
     * ([isLast]) or since.
     */
    private suspend fun renderSettle(command: ViewportCommand.Settle, samples: List<ScreenTransform>, isLast: Boolean) {
        page.isInputWaiting = !isLast || pendingWork.isNotEmpty()
        // Snapped only if it zoomed, and only while zooming is allowed.
        page.settleTransform(command.pageId, samples, command.snapPivotPx?.takeIf { isZoomAllowed() })
    }

    /**
     * The transforms [tokens] have settled. Once none is left the page has settled: the controller
     * posts it and brings the pen back. Returns whether that was the last. A one-step scroll's
     * token ([requestScroll]) never held the pen, so it is not counted.
     */
    private fun releaseTransforms(tokens: List<Int>): Boolean {
        val released = tokens.count { transforms.remove(it) != null }
        if (released == 0 || transforms.isNotEmpty()) return false
        CanvasEventBus.pageMoving.tryEmit(false)
        return true
    }

    override fun setSelectionGestureActive(active: Boolean) =
        viewModel.setSelectionGestureActive(active)

    override fun toggleTool() {
        val mode = viewModel.toolbarState.value.mode
        viewModel.onToolbarAction(ToolbarAction.ChangeMode(if (mode == Mode.Draw) Mode.Erase else Mode.Draw))
    }

    override fun toggleZen() {
        viewModel.onToolbarAction(ToolbarAction.ToggleToolbar)
    }

    override fun goToNextPage() {
        logEditorControlTower.i("Going to next page")
        viewModel.goToNextPage()
    }

    override fun goToPreviousPage() {
        logEditorControlTower.i("Going to previous page")
        viewModel.goToPreviousPage()
    }

    override fun undo() = moveHistory("Undo", history::undo)

    override fun redo() = moveHistory("Redo", history::redo)

    private fun moveHistory(what: String, move: () -> Boolean) {
        // So that what was done to the selection is the last step, and a step never changes ink that is lifted.
        dropSelection()
        scope.launch {
            logEditorControlTower.i("$what called")
            if (move()) CanvasEventBus.refreshUi.emit(Unit)
        }
    }

    fun resetZoomAndScroll() {
        val pageId = page.currentPageId
        scope.launch {
            viewportMutex.withLock { page.resetView(pageId) }
            selection.redrawPictureForZoom()
            // Request UI update
            CanvasEventBus.refreshUiImmediately.emit(Unit)
        }
    }

    /** Saves [fit] as this device's fit for the view's orientation, and takes the shown page to it. */
    fun setFit(fit: FitMode) {
        val pageId = page.currentPageId
        viewModel.saveFit(page.isLandscape, fit)
        scope.launch {
            viewportMutex.withLock { page.refit(pageId) }
            selection.redrawPictureForZoom()
            // Request UI update
            CanvasEventBus.refreshUiImmediately.emit(Unit)
        }
    }

    /** Moves what is below the open cut by [offset], down or to the right, and closes the cut. */
    private fun onOpenPageCut(offset: Offset) {
        val cutLine = viewModel.selectionState.firstPageCut ?: return
        val pageId = viewModel.selectionState.cutPageId ?: return
        if (offset.x < 0 || offset.y < 0) return
        val below = Ink(divideStrokesFromCut(page.pageDataManager.getStrokes(pageId), cutLine).second)
        if (below.isEmpty) return
        history.commit(InkEdit(removed = below, added = below.movedBy(offset)))
        viewModel.selectionState.reset()
    }

    override val isPageReady: Boolean
        get() = page.pageReady

    override fun showHint(text: String) = viewModel.showHint(text)

    /**
     * Selects synchronously, so the selection is active before the gesture clears its own flag
     * and the pen never turns on in between. The selection takes its own EPD refresh handle
     * before the gesture receiver releases the gesture's.
     */
    override fun selectRectangle(rect: Rect) {
        dropSelection()
        selectContentInRectangle(page, selection, viewModel, rect)
    }

    @IgnorableReturnValue
    override fun dropSelection(): Boolean = selection.drop()

}
