package com.ethran.notable.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.state.Operation
import com.ethran.notable.editor.state.PlacementMode
import com.ethran.notable.editor.state.SelectionState
import com.ethran.notable.editor.utils.DeviceCompat
import com.ethran.notable.editor.utils.offsetStroke
import com.ethran.notable.editor.utils.refreshScreen
import com.ethran.notable.editor.utils.selectImagesAndStrokes
import com.ethran.notable.editor.utils.selectContentInRectangle
import com.ethran.notable.gestures.GestureActions
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Date
import java.util.UUID

class EditorControlTower(
    private val scope: CoroutineScope,
    val page: PageView,
    private var history: History,
    private val viewModel: EditorViewModel,
    private val clipboardStore: ClipboardStore,
) : GestureActions {
    // Held by every change of the viewport: scrolls, transforms, fit and reset.
    private val viewportMutex = Mutex()
    private val logEditorControlTower = ShipBook.getLogger("EditorControlTower")
    private var changePageObserverJob: Job? = null

    /** Transform [token] on [pageId] ended; it zoomed about [zoomPivotPx], or null if it did not. */
    private data class Settle(val token: Int, val pageId: String, val zoomPivotPx: Offset?)

    /**
     * Viewport work not yet rendered, for the page the gestures were made on: a one-finger [scroll]
     * (or a pan over an open page cut), two-finger [samples] of transform [token] in the order made,
     * and the transforms that ended since ([settles]). Input adds into this; a single consumer
     * coroutine drains and renders it. StateFlow conflation means a burst of input collapses to one
     * render pass per frame the renderer can keep up with.
     */
    private data class PendingViewportWork(
        val pageId: String = "",
        val scroll: Offset = Offset.Zero,
        val samples: List<ScreenTransform> = emptyList(),
        val token: Int = 0,
        val settles: List<Settle> = emptyList(),
    ) {
        val isEmpty: Boolean get() = scroll == Offset.Zero && samples.isEmpty() && settles.isEmpty()
    }

    private val pendingWork = MutableStateFlow(PendingViewportWork())
    private var viewportWorkJob: Job? = null

    // Transforms begun and not settled yet; the pen stays off while there is one. Main thread only.
    private val unsettledTransforms = mutableSetOf<Int>()
    private var lastTransformToken = 0

    fun registerObservers() {
        startViewportWork()
        if (changePageObserverJob?.isActive == true) return

        changePageObserverJob = scope.launch {
            CanvasEventBus.changePage.collect { pageId ->
                logEditorControlTower.d("Change to page $pageId")

                // Switch to Main thread for Compose state mutations
                withContext(Dispatchers.Main) {
                    viewModel.changePage(pageId)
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
        // Nothing will settle them now; the pen must not stay off.
        unsettledTransforms.clear()
        viewModel.setTransformUnsettled(false)
    }

    override fun requestScroll(delta: Offset) {
        if (delta == Offset.Zero || !page.isTransformationAllowed) return
        addWork { it.copy(scroll = it.scroll + delta) }
    }

    override fun beginTransform(): Int {
        val token = ++lastTransformToken
        unsettledTransforms += token
        viewModel.setTransformUnsettled(true)
        return token
    }

    override fun requestTransform(token: Int, pan: Offset, scaleFactor: Float, zoomPivotPx: Offset) {
        if (!page.isTransformationAllowed) return
        // A pan over an open page cut moves the cut, not the view.
        if (isPageCutOpen()) return requestScroll(pan)
        val factor = if (isZoomAllowed()) scaleFactor else 1f
        if (pan == Offset.Zero && factor == 1f) return
        addWork { it.copy(samples = it.samples + ScreenTransform(pan, factor, zoomPivotPx), token = token) }
    }

    override fun settleTransform(token: Int, lastZoomPivotPx: Offset?) {
        val pageId = page.currentPageId
        addWork { it.copy(settles = it.settles + Settle(token, pageId, lastZoomPivotPx)) }
    }

    private fun isPageCutOpen(): Boolean =
        viewModel.toolbarState.value.mode == Mode.Select && viewModel.selectionState.firstPageCut != null

    // Zooming under an active selection (floating bitmap, in-progress page cut) would desync the
    // screen-space overlay from the strokes below it; with the select tool merely armed, zooming is fine.
    private fun isZoomAllowed(): Boolean =
        !viewModel.selectionState.isNonEmpty() && viewModel.selectionState.firstPageCut == null

    /** Adds work for the shown page. Non-blocking; see [startViewportWork]. */
    private fun addWork(add: (PendingViewportWork) -> PendingViewportWork) {
        val pageId = page.currentPageId
        // Work for another page replaces what is left of the previous page's, except the settles,
        // which still have to let the pen draw again.
        pendingWork.update {
            add(if (it.pageId == pageId) it else PendingViewportWork(pageId, settles = it.settles))
        }
    }

    /**
     * Single consumer that drains [pendingWork] and renders it. Draining atomically resets the
     * accumulator, so any input that arrives while a render is in flight piles onto a fresh one and
     * is picked up on the next pass. Work for a page no longer shown changes nothing.
     */
    private fun startViewportWork() {
        if (viewportWorkJob?.isActive == true) return
        viewportWorkJob = scope.launch(Dispatchers.Main.immediate) {
            pendingWork.collect {
                val work = pendingWork.getAndUpdate { PendingViewportWork(it.pageId) }
                if (work.isEmpty) return@collect
                val pageId = work.pageId
                val settles = work.settles.filter { it.pageId == pageId }
                viewportMutex.withLock {
                    if (work.scroll != Offset.Zero) {
                        if (isPageCutOpen()) {
                            // Dropped if queued on a page left; the cut belongs to that page.
                            if (pageId == page.currentPageId) onOpenPageCut(work.scroll / page.zoom)
                        } else {
                            onPageScroll(pageId, -work.scroll)
                        }
                    }
                    if (settles.isNotEmpty()) {
                        // Snapped only if it zoomed, and only while zooming is allowed.
                        val pivot = settles.last().zoomPivotPx?.takeIf { isZoomAllowed() }
                        page.settleTransform(pageId, work.samples, pivot)
                    } else if (work.samples.isNotEmpty()) {
                        page.previewTransform(pageId, work.token, work.samples)
                    }
                }
                CanvasEventBus.refreshUiImmediately.emit(Unit)
                val settled = work.settles.map { it.token }
                if (settled.isNotEmpty()) scope.launch(Dispatchers.Main) {
                    // The settled page is posted with the pen still off, and reaches the panel
                    // before the pen comes on: a post the pen comes on under is lost, and one that
                    // lands after turns the pen off under the user's stroke.
                    delay(DeviceCompat.postSettleMillis())
                    releaseTransforms(settled)
                }
            }
        }
    }

    /** The transforms [tokens] have settled: the pen may draw again once none is left. */
    private fun releaseTransforms(tokens: List<Int>) {
        if (!unsettledTransforms.removeAll(tokens.toSet()) || unsettledTransforms.isNotEmpty()) return
        viewModel.setTransformUnsettled(false)
    }

    override fun setTouchGestureActive(active: Boolean) =
        viewModel.setTouchGestureActive(active)

    override fun toggleTool() {
        val mode = viewModel.toolbarState.value.mode
        viewModel.onToolbarAction(ToolbarAction.ChangeMode(if (mode == Mode.Draw) Mode.Erase else Mode.Draw))
    }

    override fun toggleZen() {
        viewModel.onToolbarAction(ToolbarAction.ToggleToolbar)
    }

    fun getSnapshotOfSelectionState(): SelectionState {
        return viewModel.selectionState
    }

    fun getSelectedBitmap(): Bitmap {
        return requireNotNull(viewModel.selectionState.selectedBitmap)
    }

    override fun goToNextPage() {
        logEditorControlTower.i("Going to next page")
        viewModel.goToNextPage()
    }

    override fun goToPreviousPage() {
        logEditorControlTower.i("Going to previous page")
        viewModel.goToPreviousPage()
    }

    override fun undo() {
        scope.launch {
            logEditorControlTower.i("Undo called")
            history.undo()
//            CanvasEventBus.refreshUi.emit(Unit)
        }
    }

    override fun redo() {
        scope.launch {
            logEditorControlTower.i("Redo called")
            history.redo()
//            CanvasEventBus.refreshUi.emit(Unit)
        }
    }

    fun resetZoomAndScroll() {
        val pageId = page.currentPageId
        scope.launch {
            viewportMutex.withLock { page.resetView(pageId) }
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
            // Request UI update
            CanvasEventBus.refreshUiImmediately.emit(Unit)
        }
    }

    private fun onOpenPageCut(offset: Offset) {
        val cutLine = viewModel.selectionState.firstPageCut ?: return
        val result = page.applyPageCutOffset(cutLine, offset) ?: return

        // commit to history
        history.addOperationsToHistory(
            page.currentPageId,
            listOf(
                Operation.DeleteStroke(result.movedStrokes.map { it.id }),
                Operation.AddStroke(result.previousStrokes)
            )
        )

        viewModel.selectionState.reset()
    }

    private suspend fun onPageScroll(pageId: String, dragDelta: Offset) {
        // scroll is in Page coordinates
        if (GlobalAppSettings.current.simpleRendering)
            page.simpleUpdateScroll(pageId, dragDelta)
        else
            page.updateScroll(pageId, dragDelta)
    }


    // when selection is moved, we need to redraw canvas
    fun applySelectionDisplace() {
        viewModel.selectionState.applySelectionDisplaceAndCommit(page, history)
        scope.launch {
            CanvasEventBus.refreshUi.emit(Unit)
        }
    }

    fun deleteSelection() {
        viewModel.selectionState.deleteSelectionAndCommit(page, history)
        scope.launch {
            CanvasEventBus.refreshUi.emit(Unit)
        }
    }

    fun changeSizeOfSelection(scale: Int) {
        if (!viewModel.selectionState.selectedImages.isNullOrEmpty())
            viewModel.selectionState.resizeImages(scale, page)
        if (!viewModel.selectionState.selectedStrokes.isNullOrEmpty())
            viewModel.selectionState.resizeStrokes(scale, scope, page)
        // Emit a refresh signal to update UI
        scope.launch {
            CanvasEventBus.refreshUi.emit(Unit)
        }
    }

    fun duplicateSelection() {
        // finish ongoing movement
        applySelectionDisplace()
        viewModel.selectionState.duplicateSelection()

    }

    fun cutSelectionToClipboard(context: Context) {
        clipboardStore.set(viewModel.selectionState.selectionToClipboard(page.scroll, context))
        deleteSelection()
        showHint("Content cut to clipboard")
    }

    fun copySelectionToClipboard(context: Context) {
        clipboardStore.set(viewModel.selectionState.selectionToClipboard(page.scroll, context))
    }


    fun pasteFromClipboard() {
        // finish ongoing movement
        applySelectionDisplace()

        val (strokes, images) = clipboardStore.get() ?: return

        val now = Date()
        val scrollPos = page.scroll

        val pastedStrokes = strokes.map {
            offsetStroke(it, offset = scrollPos).copy(
                // change the pasted strokes' ids - it's a copy
                id = UUID
                    .randomUUID()
                    .toString(),
                createdAt = now,
                // set the pageId to the current page
                pageId = this.page.currentPageId
            )
        }

        val pastedImages = images.map {
            it.copy(
                // change the pasted images' ids - it's a copy
                id = UUID
                    .randomUUID()
                    .toString(),
                x = it.x + scrollPos.x.toInt(),
                y = it.y + scrollPos.y.toInt(),
                createdAt = now,
                // set the pageId to the current page
                pageId = this.page.currentPageId
            )
        }

        selectImagesAndStrokes(
            scope = scope,
            page = page,
            viewModel = viewModel,
            imagesToSelect = pastedImages,
            strokesToSelect = pastedStrokes
        )
        viewModel.selectionState.placementMode = PlacementMode.Paste

        showHint("Pasted content from clipboard")
    }

    override fun showHint(text: String) = viewModel.showHint(text)

    /**
     * Selects synchronously, so the selection is active before the gesture clears its own flag
     * and the pen never turns on in between. The selection takes its own EPD refresh handle
     * before the gesture receiver releases the gesture's.
     */
    override fun selectRectangle(rect: Rect) = selectContentInRectangle(page, scope, viewModel, rect)

}
