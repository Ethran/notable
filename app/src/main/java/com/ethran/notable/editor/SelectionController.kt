package com.ethran.notable.editor

import android.graphics.Bitmap
import androidx.annotation.MainThread
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.toOffset
import com.ethran.notable.R
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.PageEdit
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.state.Selection
import com.ethran.notable.editor.state.SelectionState
import com.ethran.notable.editor.utils.imageBoundsInt
import com.ethran.notable.editor.utils.movedBy
import com.ethran.notable.editor.utils.pictureScale
import com.ethran.notable.editor.utils.selectionBitmap
import com.ethran.notable.editor.utils.selectionBounds
import com.ethran.notable.editor.utils.sizeAt
import com.ethran.notable.io.copyBitmapToClipboard
import com.ethran.notable.io.shareBitmap
import com.ethran.notable.utils.checkMainThread
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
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
            SelectionAction.Share -> pictureToSend()?.let { shareBitmap(page.context, it) }
            SelectionAction.Delete -> delete()
            is SelectionAction.Resize -> resize(action.percent)
            SelectionAction.Cut -> if (copyToClipboard()) {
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
     * Selects [content] of the pages shown, unless they are read-only or another one is opening. What is selected now is put down.
     * [lifted] is the part of it that is on the pages already: all of it, or nothing for a paste or a new photo.
     */
    fun select(content: PageContent, lifted: PageContent = content) {
        log.v("select: images=${content.images.size}, strokes=${content.strokes.size}, from the page=${!lifted.isEmpty}")
        if (isPageLeaving || page.isReadOnly) return
        // It floats in the coordinates of one page, and goes to the pages it is put down on.
        val pageId = page.currentPageId
        val floating = page.shownPages.inCoordinatesOf(pageId, content)
        val bounds = selectionBounds(floating)
        val picture = selectionBitmap(page, bounds, floating)
        open(Selection(pageId, floating, lifted, bounds, picture, isPictureWhole = areAllRead(floating)))
        page.drawAreaPageCoordinates(bounds)
        refreshPage()
        fillInPicture()
    }

    /** Puts the open selection down where it is. Returns whether there was one. */
    @IgnorableReturnValue
    fun drop(): Boolean {
        val selection = state.selection ?: return false
        state.returnLifted()
        write(selection)
        state.reset()
        refreshIfPenStaysOff()
        return true
    }

    fun paste() {
        val refusal = page.readOnlyReason ?: R.string.page_still_loading.takeIf { isPageLeaving }
        if (refusal != null) {
            viewModel.showHint(page.context.getString(refusal))
            return
        }
        val copied = clipboardStore.get() ?: return
        select(copied.movedBy(page.scroll).withNewIds(page.currentPageId), lifted = PageContent())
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

    /**
     * If the picture lacks images, or pixels of them, reads those and draws it again, as the selection is by then.
     * Drawn with them it lacks nothing any more, so it ends there.
     */
    private fun fillInPicture() {
        imagesJob?.cancel()
        val selection = state.selection ?: return
        val scale = pictureScale(selection.bounds, page.zoom)
        if (!page.contentPainter.lacksImages(selection.content.images, scale, selection.bounds)) return
        imagesJob = scope.launch {
            page.contentPainter.readImages(selection.content.images, scale)
            redrawPicture()
        }
    }

    /** Whether a picture of [content] drawn now has all its images. */
    private fun areAllRead(content: PageContent): Boolean = content.images.all { page.contentPainter.hasImage(it) }

    /** The selection's picture, for another app; null, with a message, while its images are read or if it lacks one. */
    private fun pictureToSend(): Bitmap? {
        val selection = state.selection ?: return null
        val problem = when {
            imagesJob?.isActive == true -> "An image is still loading"
            // Its file can't be read, or there was no memory to draw the picture again with it.
            !selection.isPictureWhole -> "An image in the selection couldn't be loaded"
            else -> return selection.picture
        }
        viewModel.showHint(problem)
        return null
    }

    private fun delete() {
        checkMainThread("SelectionController.delete")
        val selection = state.selection ?: return
        // Undo brings a moved or resized selection back as it was. A copy or paste isn't on the page yet: it comes back
        // where it was shown, and the next undo takes it away, as if it had been put down and then deleted.
        if (selection.lifted.isEmpty) {
            val shown = page.shownPages.assignToPages(selection.movedContent())
            history.record(PageEdit(added = shown))
            history.record(PageEdit(removed = shown))
        } else history.commitWithoutDrawing(PageEdit(removed = selection.lifted))
        state.reset()
        refreshIfPenStaysOff()
    }

    private fun resize(percent: Int) {
        val selection = state.selection?.takeIf { it.isResizable } ?: return
        val image = selection.content.images.single().let {
            it.copy(height = it.height + it.height * percent / 100, width = it.width + it.width * percent / 100)
        }
        // It grows and shrinks around its middle: moved back by half the size change.
        val back = IntOffset(image.width * percent / 200, image.height * percent / 200)
        val resized = selection.copy(
            content = PageContent(images = listOf(image)),
            bounds = imageBoundsInt(listOf(image)),
            displacement = selection.displacement - back,
            isResized = true,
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
        open(
            selection.copy(
                content = selection.content.withNewIds(selection.pageId),
                lifted = PageContent(),
                displacement = selection.displacement + IntOffset(DUPLICATE_SHIFT, DUPLICATE_SHIFT),
            )
        )
        refreshPage()
    }

    /** Copies the selection for this app, and its picture for others. Returns whether it did: not without the picture. */
    @IgnorableReturnValue
    private fun copyToClipboard(): Boolean {
        val selection = state.selection ?: return false
        val picture = pictureToSend() ?: return false
        copyBitmapToClipboard(page.context, picture)
        val scroll = page.shownPages[selection.pageId]?.viewport?.scroll ?: page.scroll
        clipboardStore.set(selection.content.movedBy(-scroll))
        return true
    }

    /** Opens [new]. The selection open before is put down where it is; the screen stays on fast refresh. */
    private fun open(new: Selection) {
        val before = state.selection
        // First, so that the page is drawn with the ink of the one before and without the new one's.
        state.open(new)
        before?.let { write(it) }
    }

    /** Writes [selection] to the pages where it is now, as one undo step. They must draw its ink again by then. */
    private fun write(selection: Selection) {
        checkMainThread("SelectionController.write")
        if (selection.isChanged)
            history.commitWithoutDrawing(PageEdit(removed = selection.lifted, added = selection.movedContent()))
        // Where it was lifted off, the pages have been drawn without it since.
        page.shownPages[selection.pageId]?.let { page.drawAreaScreenCoordinates(it.viewport.toScreen(selection.movedBounds)) }
    }

    /** Its content, where it is now. */
    private fun Selection.movedContent(): PageContent = content.movedBy(displacement.toOffset())

    /** A copy of this for page [pageId], with ids of its own. */
    private fun PageContent.withNewIds(pageId: String): PageContent {
        val now = Date()
        return PageContent(
            strokes.map { it.copy(id = newId(), createdAt = now, pageId = pageId) },
            images.map { it.copy(id = newId(), createdAt = now, pageId = pageId) },
        )
    }

    /** The same selection with its picture drawn again, or null if there is no memory for that. */
    private fun Selection.withPictureRedrawn(): Selection? = try {
        copy(picture = selectionBitmap(page, bounds, content), isPictureWhole = areAllRead(content))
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
