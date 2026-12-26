package com.ethran.notable.editor

import androidx.annotation.MainThread
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.toOffset
import com.ethran.notable.data.Ink
import com.ethran.notable.data.InkEdit
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.state.ClipboardContent
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.state.Selection
import com.ethran.notable.editor.state.SelectionState
import com.ethran.notable.editor.utils.imageBoundsInt
import com.ethran.notable.editor.utils.offsetImage
import com.ethran.notable.editor.utils.offsetStroke
import com.ethran.notable.editor.utils.pictureScale
import com.ethran.notable.editor.utils.selectionBitmap
import com.ethran.notable.editor.utils.selectionBounds
import com.ethran.notable.editor.utils.sizeAt
import com.ethran.notable.io.copyBitmapToClipboard
import com.ethran.notable.io.shareBitmap
import com.ethran.notable.utils.checkMainThread
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.Date
import java.util.UUID

private val log = ShipBook.getLogger("SelectionController")

/** How far beside the original a duplicate is shown, in page pixels. */
private const val DUPLICATE_SHIFT = 50

/** What the user does to the open selection, on its picture or with its buttons. */
sealed interface SelectionAction {
    data object StartDrag : SelectionAction

    /** One step of a drag, in screen pixels. */
    data class Drag(val by: Offset) : SelectionAction
    data object PutDown : SelectionAction
    data object Share : SelectionAction
    data object Delete : SelectionAction
    data class Resize(val percent: Int) : SelectionAction
    data object Cut : SelectionAction
    data object Copy : SelectionAction
    data object Duplicate : SelectionAction
}

/**
 * Everything that is done to a selection: opens one on what is shown, a page or a strip, changes it, and writes it back
 * to its pages as one undo step. [state] holds it for the UI.
 */
@MainThread
class SelectionController(
    private val scope: CoroutineScope,
    val page: PageView,
    private val history: History,
    private val viewModel: EditorViewModel,
    private val clipboardStore: ClipboardStore,
) {
    val state: SelectionState = viewModel.selectionState

    // The open selection's displacement in screen pixels: rounding every step to page pixels would add up.
    private var screenDisplacement = Offset.Zero

    fun onAction(action: SelectionAction) {
        when (action) {
            SelectionAction.StartDrag ->
                screenDisplacement = page.applyZoom(state.selection?.displacement ?: IntOffset.Zero).toOffset()

            is SelectionAction.Drag -> {
                screenDisplacement += action.by
                state.update { it.copy(displacement = page.removeZoom(screenDisplacement.round())) }
            }

            SelectionAction.PutDown -> drop()
            SelectionAction.Share -> state.selection?.let { shareBitmap(page.context, it.picture) }
            SelectionAction.Delete -> delete()
            is SelectionAction.Resize -> resize(action.percent)
            SelectionAction.Cut -> {
                copyToClipboard()
                delete()
                viewModel.showHint("Content cut to clipboard")
            }

            SelectionAction.Copy -> copyToClipboard()
            SelectionAction.Duplicate -> duplicate()
        }
    }

    /** Whether another page is opening. A selection made now would be lost with the page still shown. */
    private val isPageLeaving: Boolean
        get() = viewModel.pageRequest.value.let { it != null && it.pageId != page.currentPageId }

    /**
     * Selects [ink] of the pages shown, unless another page is opening. What is selected now is put down. The pages are
     * drawn without what is [lifted] off them: nothing if no page has the ink yet, which is then put down as a paste.
     */
    fun select(ink: Ink, lifted: Ink = ink) {
        log.v("select: images=${ink.images.size}, strokes=${ink.strokes.size}, paste=${lifted.isEmpty}")
        if (isPageLeaving) return
        // It floats in the coordinates of one page, and goes to the pages it is put down on.
        val pageId = page.currentPageId
        val floating = page.shownPages.onto(pageId, ink)
        val bounds = selectionBounds(floating)
        open(Selection(pageId, floating, lifted, bounds, selectionBitmap(page, bounds, floating)))
        page.drawAreaPageCoordinates(bounds)
        refreshPage()
    }

    /** Puts the open selection down where it is. Returns whether there was one. */
    @IgnorableReturnValue
    fun drop(): Boolean {
        val selection = state.selection ?: return false
        state.returnInk()
        write(selection)
        state.reset()
        refreshIfPenStaysOff()
        return true
    }

    fun paste() {
        if (isPageLeaving || !page.pageReady) {
            viewModel.showHint("The page is still loading")
            return
        }
        val (strokes, images) = clipboardStore.get() ?: return
        val now = Date()
        val scroll = page.scroll
        val pageId = page.currentPageId
        // What is pasted is a copy, so it gets new ids.
        val pasted = Ink(
            strokes = strokes.map { offsetStroke(it, scroll).copy(id = newId(), createdAt = now, pageId = pageId) },
            images = images.map {
                it.copy(
                    id = newId(), x = it.x + scroll.x.toInt(), y = it.y + scroll.y.toInt(),
                    createdAt = now, pageId = pageId,
                )
            },
        )
        select(pasted, lifted = Ink())
        viewModel.showHint("Pasted content from clipboard")
    }

    /** Draws the picture again if it would have another size at the page's zoom. */
    fun redrawPictureForZoom() {
        val selection = state.selection ?: return
        val size = selection.bounds.sizeAt(pictureScale(selection.bounds, page.zoom))
        if (size == IntSize(selection.picture.width, selection.picture.height)) return
        state.update { it.withPictureRedrawn() }
    }

    private fun delete() {
        checkMainThread("SelectionController.delete")
        val selection = state.selection ?: return
        // Undo brings a moved or resized selection back as it was, a copy or paste (on no page yet) where it was shown.
        if (selection.lifted.isEmpty) history.record(InkEdit(removed = page.shownPages.placed(selection.moved())))
        else history.commit(InkEdit(removed = selection.lifted))
        state.reset()
        refreshIfPenStaysOff()
    }

    private fun resize(percent: Int) {
        val selection = state.selection?.takeIf { it.isResizable } ?: return
        val image = selection.ink.images.single().let {
            it.copy(height = it.height + it.height * percent / 100, width = it.width + it.width * percent / 100)
        }
        // It grows and shrinks around its middle: moved back by half the size change.
        val back = IntOffset(image.width * percent / 200, image.height * percent / 200)
        val resized = try {
            selection.copy(
                ink = Ink(images = listOf(image)),
                bounds = imageBoundsInt(listOf(image)),
                displacement = selection.displacement - back,
                isResized = true,
            ).withPictureRedrawn()
        } catch (e: OutOfMemoryError) {
            log.e("No memory for the resized picture", e)
            viewModel.showHint("Image is too large to resize.", durationMs = 3000)
            return
        }
        state.update { resized }
        refreshPage()
    }

    private fun duplicate() {
        val selection = state.selection ?: return
        val now = Date()
        open(
            selection.copy(
                ink = Ink(
                    selection.ink.strokes.map { it.copy(id = newId(), createdAt = now) },
                    selection.ink.images.map { it.copy(id = newId(), createdAt = now) },
                ),
                lifted = Ink(),
                displacement = selection.displacement + IntOffset(DUPLICATE_SHIFT, DUPLICATE_SHIFT),
            )
        )
        refreshPage()
    }

    private fun copyToClipboard() {
        val selection = state.selection ?: return
        val scroll = page.shownPages[selection.pageId]?.viewport?.scroll ?: page.scroll
        copyBitmapToClipboard(page.context, selection.picture)
        clipboardStore.set(
            ClipboardContent(
                strokes = selection.ink.strokes.map { offsetStroke(it, -scroll) },
                images = selection.ink.images.map { it.copy(x = it.x - scroll.x.toInt(), y = it.y - scroll.y.toInt()) },
            )
        )
    }

    /** Opens [new]. The selection open before is put down where it is; the screen stays on fast refresh. */
    private fun open(new: Selection) {
        val before = state.selection
        // First, so that the pages are drawn with the ink of the one before and without the new one's.
        state.open(new)
        before?.let { write(it) }
    }

    /** Writes [selection] to the pages where it is now, as one undo step. They must draw its ink again by then. */
    private fun write(selection: Selection) {
        checkMainThread("SelectionController.write")
        if (selection.isChanged) history.commit(InkEdit(removed = selection.lifted, added = selection.moved()))
        else page.drawEdited(InkEdit(removed = selection.lifted))
    }

    /** Its ink where it is now. */
    private fun Selection.moved(): Ink {
        val offset = displacement.toOffset()
        return Ink(ink.strokes.map { offsetStroke(it, offset) }, ink.images.map { offsetImage(it, offset) })
    }

    /** The same selection with its picture drawn again: after its content changed, or for another zoom. */
    private fun Selection.withPictureRedrawn() = copy(picture = selectionBitmap(page, bounds, ink))

    private fun newId() = UUID.randomUUID().toString()

    /**
     * Shows the page once a selection is gone. If the pen may draw again, the canvas shows the page as it turns it on:
     * another refresh then would turn it off again until the screen has settled.
     */
    private fun refreshIfPenStaysOff() {
        if (!viewModel.toolbarState.value.isDrawing) refreshPage()
    }

    private fun refreshPage() {
        scope.launch { CanvasEventBus.refreshUi.emit(Unit) }
    }
}
