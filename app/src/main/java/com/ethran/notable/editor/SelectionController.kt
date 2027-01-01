package com.ethran.notable.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.annotation.MainThread
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.toOffset
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.state.ClipboardContent
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.state.Operation
import com.ethran.notable.editor.state.PlacementMode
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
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
 * Everything that is done to a selection: opens one on the shown page, changes it, and writes it back to the page as
 * one undo step. [state] holds it for the UI.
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
            SelectionAction.Share -> state.selection?.let { sendPicture(it, ::shareBitmap) }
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

    /** Selects [images] and [strokes], unless another page is opening. What is selected now is put down. */
    fun select(images: List<Image>, strokes: List<Stroke>, mode: PlacementMode = PlacementMode.Move) {
        log.v("select: images=${images.size}, strokes=${strokes.size}, mode=$mode")
        if (isPageLeaving) return
        val bounds = selectionBounds(images, strokes)
        val picture = selectionBitmap(page, bounds, images, strokes)
        open(Selection(images, strokes, mode, bounds, picture, isPictureWhole = areAllRead(images, bounds)))
        page.drawAreaPageCoordinates(bounds)
        refreshPage()
        fillInPicture()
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
        select(
            images = images.map {
                it.copy(
                    id = newId(), x = it.x + scroll.x.toInt(), y = it.y + scroll.y.toInt(),
                    createdAt = now, pageId = pageId,
                )
            },
            strokes = strokes.map { offsetStroke(it, scroll).copy(id = newId(), createdAt = now, pageId = pageId) },
            mode = PlacementMode.Paste,
        )
        viewModel.showHint("Pasted content from clipboard")
    }

    /** Draws the picture again if it would have another size at the page's zoom. */
    fun redrawPictureForZoom() {
        val selection = state.selection ?: return
        val size = selection.bounds.sizeAt(pictureScale(selection.bounds, page.zoom))
        if (size == IntSize(selection.picture.width, selection.picture.height)) return
        redrawPicture()
    }

    private fun redrawPicture() {
        state.update { it.withPictureRedrawn() ?: it }
        fillInPicture()
    }

    private var imagesJob: Job? = null

    /** If the picture lacks images, or pixels of them, reads those and draws it again as the selection is by then. */
    private fun fillInPicture() {
        imagesJob?.cancel()
        val selection = state.selection ?: return
        val scale = pictureScale(selection.bounds, page.zoom)
        if (!page.imageCache.lacks(selection.images, scale, selection.bounds)) return
        imagesJob = scope.launch {
            readImages(selection)
            redrawPicture()
        }
    }

    private suspend fun readImages(selection: Selection) =
        page.imageCache.decodeAhead(selection.images, pictureScale(selection.bounds, page.zoom), selection.bounds)

    /** Whether a picture of [bounds] drawn now has all of [images], with all the pixels they can have. */
    private fun areAllRead(images: List<Image>, bounds: Rect): Boolean =
        images.all { page.imageCache.bitmapOf(it) != null } &&
            !page.imageCache.lacks(images, pictureScale(bounds, page.zoom), bounds)

    /**
     * Hands [selection]'s picture to [receiver]: at once if it has all its images, or when they are read. By then the
     * selection can be gone. Says so if an image is missing all the same, or if nothing is sent.
     */
    @IgnorableReturnValue
    private fun sendPicture(selection: Selection, receiver: (Context, Bitmap) -> Unit): Job =
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val sent = if (selection.isPictureWhole) selection else {
                readImages(selection)
                selection.withPictureRedrawn()
            }
            sent?.let { receiver(page.context, it.picture) }
            val problem = when {
                sent == null -> "Not enough memory for the selection's picture."
                !sent.isPictureWhole -> "An image that can't be read is missing from the picture."
                else -> return@launch
            }
            viewModel.showHint(problem, durationMs = 3000)
        }

    private fun delete() {
        checkMainThread("SelectionController.delete")
        val selection = state.selection ?: return
        // Undo brings a moved or resized selection back as it was, a copy or paste where it was shown.
        val isMove = selection.mode == PlacementMode.Move
        val undo = mutableListOf<Operation>()
        if (selection.images.isNotEmpty()) {
            page.removeImages(selection.images.map { it.id })
            undo += Operation.AddImage(if (isMove) selection.originalImages else selection.movedImages())
        }
        if (selection.strokes.isNotEmpty()) {
            page.removeStrokes(selection.strokes.map { it.id })
            undo += Operation.AddStroke(if (isMove) selection.originalStrokes else selection.movedStrokes())
        }
        history.addOperationsToHistory(page.currentPageId, undo)
        state.reset()
        refreshIfPenStaysOff()
    }

    private fun resize(percent: Int) {
        val selection = state.selection?.takeIf { it.isResizable } ?: return
        val image = selection.images.single().let {
            it.copy(height = it.height + it.height * percent / 100, width = it.width + it.width * percent / 100)
        }
        // It grows and shrinks around its middle: moved back by half the size change.
        val back = IntOffset(image.width * percent / 200, image.height * percent / 200)
        val resized = selection.copy(
            images = listOf(image),
            bounds = imageBoundsInt(listOf(image)),
            displacement = selection.displacement - back,
        ).withPictureRedrawn()
        if (resized == null) {
            viewModel.showHint("Image is too large to resize.", durationMs = 3000)
            return
        }
        state.update { resized }
        refreshPage()
        fillInPicture()
    }

    private fun duplicate() {
        val selection = state.selection ?: return
        val now = Date()
        open(
            selection.copy(
                images = selection.images.map { it.copy(id = newId(), createdAt = now) },
                strokes = selection.strokes.map { it.copy(id = newId(), createdAt = now) },
                mode = PlacementMode.Paste,
                displacement = selection.displacement + IntOffset(DUPLICATE_SHIFT, DUPLICATE_SHIFT),
            )
        )
        refreshPage()
    }

    private var copyJob: Job? = null

    private fun copyToClipboard() {
        val selection = state.selection ?: return
        val scroll = page.scroll
        // A copy that still waits for its images would replace this one.
        copyJob?.cancel()
        copyJob = sendPicture(selection, ::copyBitmapToClipboard)
        clipboardStore.set(
            ClipboardContent(
                strokes = selection.strokes.map { offsetStroke(it, -scroll) },
                images = selection.images.map { it.copy(x = it.x - scroll.x.toInt(), y = it.y - scroll.y.toInt()) },
            )
        )
    }

    /** Opens [new]. The selection open before is put down where it is; the screen stays on fast refresh. */
    private fun open(new: Selection) {
        val before = state.selection
        // First, so that the page is drawn with the ink of the one before and without the new one's.
        state.open(new)
        before?.let { write(it) }
    }

    /** Writes [selection] to the page where it is now, as one undo step. The page must draw its ink again by then. */
    private fun write(selection: Selection) {
        checkMainThread("SelectionController.write")
        val isMove = selection.mode == PlacementMode.Move
        val isChanged = !isMove || selection.displacement != IntOffset.Zero ||
            selection.strokes != selection.originalStrokes || selection.images != selection.originalImages
        if (isChanged) {
            val undo = mutableListOf<Operation>()
            val strokes = selection.movedStrokes()
            // A move updates what is stored, in place. Deleting and adding it again could run in the wrong order.
            if (strokes.isNotEmpty()) undo += if (isMove) {
                page.updateStrokes(strokes)
                Operation.UpdateStroke(selection.originalStrokes)
            } else {
                page.addStrokes(strokes)
                Operation.DeleteStroke(strokes.map { it.id })
            }
            val images = selection.movedImages()
            if (images.isNotEmpty()) undo += if (isMove) {
                page.updateImages(images)
                Operation.UpdateImage(selection.originalImages)
            } else {
                page.addImage(images)
                Operation.DeleteImage(images.map { it.id })
            }
            history.addOperationsToHistory(page.currentPageId, undo)
        }
        page.drawAreaPageCoordinates(selection.movedBounds)
    }

    private fun Selection.movedStrokes() = strokes.map { offsetStroke(it, displacement.toOffset()) }

    private fun Selection.movedImages() = images.map { offsetImage(it, displacement.toOffset()) }

    /** The same selection with its picture drawn again, or null if there is no memory for that. */
    private fun Selection.withPictureRedrawn(): Selection? = try {
        copy(picture = selectionBitmap(page, bounds, images, strokes), isPictureWhole = areAllRead(images, bounds))
    } catch (e: OutOfMemoryError) {
        log.e("No memory for the selection's picture", e)
        null
    }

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
