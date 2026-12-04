package com.ethran.notable.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.round
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.OperationBlock
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.state.Operation
import com.ethran.notable.editor.state.PlacementMode
import com.ethran.notable.editor.state.SelectionState
import com.ethran.notable.editor.utils.offsetStroke
import com.ethran.notable.editor.utils.refreshScreen
import com.ethran.notable.editor.utils.selectBelow
import com.ethran.notable.editor.utils.selectImagesAndStrokes
import com.ethran.notable.editor.utils.selectionBitmap
import com.ethran.notable.editor.utils.selectContentInRectangle
import com.ethran.notable.editor.utils.selectionBounds
import com.ethran.notable.gestures.GestureActions
import com.ethran.notable.io.copyBitmapToClipboard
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
import java.util.Date
import java.util.UUID

/** How long the fingers rest during a zoom before its preview is rendered properly. */
private const val PREVIEW_REFINE_DELAY_MS = 250L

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

    /** Where the page was scrolled, and the selection shown, when a scroll under it began. */
    private class ScrollUnderSelection(val pageId: String, val scroll: Offset, val startOffset: IntOffset)

    // Held until the page has settled. Main thread only.
    private var scrollUnderSelection: ScrollUnderSelection? = null

    private class SelectionToRestore(
        val pageId: String,
        val strokeIds: Set<String>,
        val imageIds: Set<String>,
        val step: OperationBlock?,
    )

    private var selectionToRestore: SelectionToRestore? = null

    fun registerObservers() {
        startViewportWork()
        if (changePageObserverJob?.isActive == true) return

        changePageObserverJob = scope.launch {
            CanvasEventBus.changePage.collect { request ->
                logEditorControlTower.d("Change to page ${request.pageId}")

                // Switch to Main thread for Compose state mutations
                withContext(Dispatchers.Main) {
                    viewModel.changePage(request.pageId, request.number)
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
        holdSelectionForScroll()
        viewModel.onViewportMoved()
        // A transform of one step, drawn on the same path, but posted as one edit: the pen is not
        // held off for it (a moving page's start and settle would post the page twice).
        val token = ++lastTransformToken
        val pageId = page.currentPageId
        pendingWork += ViewportCommand.Sample(pageId, token, ScreenTransform(pan = delta))
        pendingWork += ViewportCommand.Settle(pageId, token, snapPivotPx = null)
        workAdded.trySend(Unit)
    }

    private fun addWork(command: ViewportCommand) {
        pendingWork += command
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
        // A transform moves only the page it began on: left meanwhile, the rest of it is dropped.
        if (transform.pageId != page.currentPageId || !page.isTransformationAllowed) return
        if (scaleFactor != 1f) putDownSelectionForZoom()
        else if (pan != Offset.Zero) holdSelectionForScroll()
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

    // Zooming under an active selection (floating bitmap, in-progress page cut) would desync the
    // screen-space overlay from the strokes below it; with the select tool merely armed, zooming is fine.
    private fun isZoomAllowed(): Boolean =
        !viewModel.selectionState.isNonEmpty() && viewModel.selectionState.firstPageCut == null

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
                val settled = viewportMutex.withLock { render(commands) }
                // Once the last transform has settled, the controller posts the page itself.
                if (!releaseTransforms(settled)) CanvasEventBus.refreshUiImmediately.emit(Unit)
                (commands.last() as? ViewportCommand.Sample)?.let { refineWhenResting(it) }
                moveSelectionWithScroll()
                if (transforms.isEmpty() && pendingWork.isEmpty()) {
                    releaseSelectionAfterScroll()
                    restoreSelectionAfterZoom()
                }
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
        // First, so whether zooming is allowed is read after it: a stroke finished meanwhile (a
        // lasso) may select. No stroke starts while the page moves, the pen is off.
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
                        // Rechecked now, after the drawing wait: a selection may have come while it waited.
                        samples += next.transform.let { if (isZoomAllowed()) it else it.copy(scaleFactor = 1f) }
                        i++
                    }
                    // Over an open page cut the pans move the cut, not the view.
                    if (movedOpenPageCut(command.pageId, samples)) samples.clear()
                    val settle = commands.getOrNull(i) as? ViewportCommand.Settle
                    if (settle?.token == command.token) {
                        renderSettle(settle, samples)
                        settled += settle.token
                        i++
                    } else if (samples.isNotEmpty()) {
                        page.previewTransform(command.pageId, samples)
                    }
                }

                is ViewportCommand.Settle -> {
                    renderSettle(command, emptyList())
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
        if (pageId == page.currentPageId && pan != Offset.Zero) onOpenPageCut(pan / page.zoom)
        return true
    }

    // Snapped only if it zoomed, and only while zooming is allowed.
    private suspend fun renderSettle(command: ViewportCommand.Settle, samples: List<ScreenTransform>) =
        page.settleTransform(command.pageId, samples, command.snapPivotPx?.takeIf { isZoomAllowed() })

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

    fun getSnapshotOfSelectionState(): SelectionState {
        return viewModel.selectionState
    }

    /** The whole selection drawn as an image, or null if it does not fit in memory. */
    fun selectionImage(): Bitmap? {
        val selection = viewModel.selectionState
        val bounds = selection.selectionRect ?: return null
        return try {
            selectionBitmap(page, bounds, selection.selectedImages.orEmpty(), selection.selectedStrokes.orEmpty())
        } catch (e: OutOfMemoryError) {
            logEditorControlTower.e("Selection too large for an image", e)
            showHint("Selection too large to share as an image")
            null
        }
    }

    override fun goToNextPage() {
        logEditorControlTower.i("Going to next page")
        dropSelection()
        viewModel.goToNextPage()
    }

    override fun goToPreviousPage() {
        logEditorControlTower.i("Going to previous page")
        dropSelection()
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
        closeSelection()
        val pageId = page.currentPageId
        scope.launch {
            viewportMutex.withLock { page.resetView(pageId) }
            // Request UI update
            CanvasEventBus.refreshUiImmediately.emit(Unit)
        }
    }

    /** Saves [fit] as this device's fit for the view's orientation, and takes the shown page to it. */
    fun setFit(fit: FitMode) {
        closeSelection()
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


    // The selection is drawn at the current zoom: placed where it is before the view changes.
    private fun closeSelection() {
        val selection = viewModel.selectionState
        if (!selection.isNonEmpty() && selection.firstPageCut == null) return
        if (selection.isNonEmpty()) selection.applySelectionDisplaceAndCommit(page, history)
        selection.reset()
    }

    // when selection is moved, we need to redraw canvas
    fun applySelectionDisplace() {
        viewModel.selectionState.applySelectionDisplaceAndCommit(page, history)
        scope.launch {
            CanvasEventBus.refreshUi.emit(Unit)
        }
    }

    /** The "Select below" button was tapped ([select]) or dismissed; it goes away either way. */
    fun answerSelectBelow(select: Boolean) {
        val line = viewModel.toolbarState.value.selectBelowPrompt?.line
        if (!select || line == null) {
            viewModel.showSelectBelowPrompt(null)
            return
        }
        scope.launch(Dispatchers.Main.immediate) {
            CanvasEventBus.drawingInProgress.withLock { selectBelow(scope, page, viewModel, line) }
            viewModel.showSelectBelowPrompt(null)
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

    fun recolourSelection(color: Int) {
        viewModel.selectionState.recolourStrokes(color, page)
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
        clipboardStore.set(viewModel.selectionState.selectionToClipboard(page.scroll))
        selectionImage()?.let { copyBitmapToClipboard(context, it) }
        deleteSelection()
        showHint("Content cut to clipboard")
    }

    fun copySelectionToClipboard(context: Context) {
        clipboardStore.set(viewModel.selectionState.selectionToClipboard(page.scroll))
        selectionImage()?.let { copyBitmapToClipboard(context, it) }
        closeSelection()
        scope.launch {
            CanvasEventBus.refreshUi.emit(Unit)
        }
        showHint("Content copied to clipboard")
    }


    /** Pastes centred on [centre] (page coordinates). */
    fun pasteFromClipboard(centre: Offset) {
        if (!page.pageReady) {
            showHint("The page is still loading")
            return
        }
        // finish ongoing movement
        applySelectionDisplace()

        val (strokes, images) = clipboardStore.get() ?: return

        val now = Date()
        val bounds = selectionBounds(images, strokes)
        val shift = centre - Offset(bounds.exactCenterX(), bounds.exactCenterY())

        val pastedStrokes = strokes.map {
            offsetStroke(it, offset = shift).copy(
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
                x = it.x + shift.x.toInt(),
                y = it.y + shift.y.toInt(),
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
        selectContentInRectangle(page, scope, viewModel, rect)
    }

    override fun dropSelection(): Boolean {
        if (viewModel.selectionState.selectedBitmap == null) return false
        applySelectionDisplace()
        viewModel.selectionState.reset()
        return true
    }

    /** A scroll under an open selection: its ink stays off the page as it is drawn, and the selection moves with it. */
    private fun holdSelectionForScroll() {
        if (scrollUnderSelection != null) return
        val selection = viewModel.selectionState
        if (selection.selectedBitmap == null) return
        val startOffset = selection.selectionStartOffset ?: return
        page.floatingStrokeIds = selection.selectedStrokes.orEmpty().map { it.id }
        page.floatingImageIds = selection.selectedImages.orEmpty().map { it.id }
        scrollUnderSelection = ScrollUnderSelection(page.currentPageId, page.scroll, startOffset)
    }

    private fun moveSelectionWithScroll() {
        val held = scrollUnderSelection ?: return
        if (held.pageId != page.currentPageId) return
        viewModel.selectionState.selectionStartOffset = held.startOffset - (page.scroll - held.scroll).round()
    }

    private fun putDownSelectionForZoom() {
        val selection = viewModel.selectionState
        if (selection.selectedBitmap == null || selection.firstPageCut != null) return
        val strokeIds = selection.selectedStrokes.orEmpty().map { it.id }.toSet()
        val imageIds = selection.selectedImages.orEmpty().map { it.id }.toSet()
        val earlierStep = selection.joinsStep
        releaseSelectionAfterScroll()
        val committed = selection.applySelectionDisplaceAndCommit(page, history)
        selection.reset()
        val step = if (committed) history.lastStep(page.currentPageId) else earlierStep
        selectionToRestore = SelectionToRestore(page.currentPageId, strokeIds, imageIds, step)
    }

    private fun restoreSelectionAfterZoom() {
        val restore = selectionToRestore ?: return
        selectionToRestore = null
        if (restore.pageId != page.currentPageId) return
        val strokes = page.strokes.filter { it.id in restore.strokeIds }
        val images = page.images.filter { it.id in restore.imageIds }
        if (strokes.isEmpty() && images.isEmpty()) return
        selectImagesAndStrokes(scope, page, viewModel, images, strokes)
        viewModel.selectionState.joinsStep = restore.step
    }

    private fun releaseSelectionAfterScroll() {
        scrollUnderSelection = null
        page.floatingStrokeIds = emptyList()
        page.floatingImageIds = emptyList()
    }

}
