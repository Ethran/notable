package com.ethran.notable.editor.state

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toOffset
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.utils.imageBoundsInt
import com.ethran.notable.editor.utils.EpdRefreshArbiter
import com.ethran.notable.editor.utils.offsetImage
import com.ethran.notable.editor.utils.offsetStroke
import com.ethran.notable.editor.utils.pictureScale
import com.ethran.notable.editor.utils.selectionBitmap
import com.ethran.notable.editor.utils.sizeAt
import com.ethran.notable.io.copyBitmapToClipboard
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import java.util.Date
import java.util.UUID

private val log = ShipBook.getLogger("SelectionState")

/**
 * Represents the current state of a selection within the editor, managing the lifecycle and
 * transformations of selected items such as strokes and images.
 *
 * This class tracks the geometric boundaries, visual representation (bitmap), and
 * spatial offsets of the selected content. It provides methods for manipulating
 * the selection, including translation (moving), resizing, duplication, and
 * integration with the undo/redo history system.
 *
 * All coordinate-based properties within this class are intended to be in page coordinates
 * unless otherwise specified.
 *
 * @param onActiveChanged called synchronously, in the setter, whenever [isNonEmpty] changes. This
 * is the only writer of the editor's "selection active" flag, so the flag is never behind the
 * selection.
 */
class SelectionState(private val onActiveChanged: (Boolean) -> Unit = {}) {
    // all coordinates should be in page coordinates
    var firstPageCut by mutableStateOf<List<SimplePointF>?>(null)
    var secondPageCut by mutableStateOf<List<SimplePointF>?>(null)

    private var strokes by mutableStateOf<List<Stroke>?>(null)
    private var images by mutableStateOf<List<Image>?>(null)
    var selectedStrokes: List<Stroke>?
        get() = strokes
        set(value) {
            strokes = value
            publishActive()
        }
    var selectedImages: List<Image>?
        get() = images
        set(value) {
            images = value
            publishActive()
        }

    private var lastPublishedActive = false
    private fun publishActive() {
        val active = isNonEmpty()
        if (active == lastPublishedActive) return
        lastPublishedActive = active
        onActiveChanged(active)
    }

    // Pre-edit snapshot of a Move selection (original size AND position), captured when the
    // selection is created. resizeImages/resizeStrokes mutate selectedStrokes/Images in place, so
    // those no longer hold the originals — the Move's undo baseline must come from here, or undoing
    // a resize would restore the position but keep the new size.
    var initialSelectedStrokes: List<Stroke>? = null
    var initialSelectedImages: List<Image>? = null

    /** The ids of the ink taken off the page to float here: the page is drawn without it until it is put down. */
    var liftedIds: Set<String> = emptySet()

    /** The picture of what [selectionRect] holds, scaled to the zoom it is shown at. */
    var selectedBitmap by mutableStateOf<Bitmap?>(null)

    var selectionDisplaceOffset by mutableStateOf<IntOffset?>(null)
    var selectionRect by mutableStateOf<Rect?>(null)
    var placementMode by mutableStateOf<PlacementMode?>(null)

    // Keeps EPD animation mode on for the lifetime of the selection, so
    // moving the selected bitmap stays on fast refresh.
    private var refreshHandle: EpdRefreshArbiter.Handle? = null

    /** Acquire the animation-mode handle for this selection (idempotent). */
    fun holdRefresh() {
        if (refreshHandle == null)
            refreshHandle = EpdRefreshArbiter.acquire("selection")
    }

    /** Release the selection's animation-mode handle (idempotent). */
    fun releaseRefresh() {
        refreshHandle?.release()
        refreshHandle = null
    }

    fun reset() {
        log.v("reset")
        selectedStrokes = null
        selectedImages = null
        initialSelectedStrokes = null
        initialSelectedImages = null
        liftedIds = emptySet()
        secondPageCut = null
        firstPageCut = null
        selectedBitmap = null
        selectionRect = null
        selectionDisplaceOffset = null
        placementMode = null
        releaseRefresh()
    }

    fun isNonEmpty(): Boolean {
        return !selectedStrokes.isNullOrEmpty() || !selectedImages.isNullOrEmpty()
    }

    fun isResizable(): Boolean {
        return selectedImages?.count() == 1 && selectedStrokes.isNullOrEmpty()
    }

    fun resizeImages(scale: Int, page: PageView) {
        log.v("resizeImages: scale=$scale")
        val resized = selectedImages?.takeIf { it.isNotEmpty() }?.map { image ->
            image.copy(
                height = image.height + (image.height * scale / 100),
                width = image.width + (image.width * scale / 100)
            )
        } ?: return

        selectedImages = resized
        selectionRect = imageBoundsInt(resized)
        // It grows and shrinks around its middle: moved back by half the size change.
        val sizeChange = resized.first().let { IntOffset(it.width * scale / 200, it.height * scale / 200) }
        selectionDisplaceOffset = (selectionDisplaceOffset ?: IntOffset.Zero) - sizeChange
        drawPicture(page)
    }

    /** Draws the picture of the selection, at [page]'s zoom. */
    fun drawPicture(page: PageView) {
        val bounds = selectionRect ?: return
        selectedBitmap = selectionBitmap(page, bounds, selectedImages.orEmpty(), selectedStrokes.orEmpty())
    }

    /** Draws the picture again if it would have another size at [page]'s zoom. */
    fun sharpenPicture(page: PageView) {
        val picture = selectedBitmap ?: return
        val bounds = selectionRect ?: return
        val size = bounds.sizeAt(pictureScale(bounds, page.zoom))
        if (size != IntSize(picture.width, picture.height)) drawPicture(page)
    }

    @Suppress("UNUSED_PARAMETER")
    fun resizeStrokes(scale: Int, scope: CoroutineScope, page: PageView) {
        log.v("resizeStrokes: scale=$scale")
        //TODO: implement this
    }

    /**
     * Deletes the currently selected strokes and images from the page.
     *
     * This function identifies the selected images and strokes, removes them from the given [page],
     * and creates a list of undo [Operation]s. After deletion, it resets the selection state.
     *
     * @param page The [PageView] from which the selected items should be removed.
     * @return A list of [Operation]s that can be used to undo the deletion (e.g., re-adding the deleted items).
     */
    fun deleteSelection(page: PageView): List<Operation> {
        log.v("deleteSelection: images=${selectedImages?.size}, strokes=${selectedStrokes?.size}")
        val operationList = mutableListOf<Operation>()
        // Undo brings a moved or recoloured selection back as it was, a copy or paste where it was shown.
        val isMove = placementMode == PlacementMode.Move
        val offset = (selectionDisplaceOffset ?: IntOffset.Zero).toOffset()
        val selectedImagesToRemove = selectedImages
        if (!selectedImagesToRemove.isNullOrEmpty()) {
            val imageIds: List<String> = selectedImagesToRemove.map { it.id }
            log.i("removing images")
            page.removeImages(imageIds)
            val restored = initialSelectedImages.takeIf { isMove } ?: selectedImagesToRemove.map { offsetImage(it, offset) }
            operationList += Operation.AddImage(restored)
        }
        val selectedStrokesToRemove = selectedStrokes
        if (!selectedStrokesToRemove.isNullOrEmpty()) {
            val strokeIds: List<String> = selectedStrokesToRemove.map { it.id }
            log.i("removing strokes")
            page.removeStrokes(strokeIds)
            val restored = initialSelectedStrokes.takeIf { isMove } ?: selectedStrokesToRemove.map { offsetStroke(it, offset) }
            operationList += Operation.AddStroke(restored)
        }
        reset()
        return operationList
    }

    fun duplicateSelection() {
        log.v("duplicateSelection")
        // set operation to paste only
        placementMode = PlacementMode.Paste
        if (!selectedStrokes.isNullOrEmpty())
        // change the selected stokes' ids - it's a copy
            selectedStrokes = selectedStrokes!!.map {
                it.copy(
                    id = UUID.randomUUID().toString(), createdAt = Date()
                )
            }
        if (!selectedImages.isNullOrEmpty()) selectedImages = selectedImages!!.map {
            it.copy(
                id = UUID.randomUUID().toString(), createdAt = Date()
            )
        }
        // move the selection a bit, to show the copy
        selectionDisplaceOffset = IntOffset(
            x = (selectionDisplaceOffset?.x ?: 0) + 50,
            y = (selectionDisplaceOffset?.y ?: 0) + 50,
        )
    }

    // Moves strokes, and redraws canvas.
    fun applySelectionDisplace(page: PageView): List<Operation>? {
        log.v("applySelectionDisplace: offset=$selectionDisplaceOffset, mode=$placementMode")

        if (selectionDisplaceOffset == null) return null
        if (selectionRect == null) return null

        // get snapshot of the selection
        val selectedStrokesCopy = selectedStrokes
        val selectedImagesCopy = selectedImages
        val offset = selectionDisplaceOffset!!
        val finalZone = Rect(selectionRect!!)
        finalZone.offset(offset.x, offset.y)

        // From here on the page is drawn with it again.
        liftedIds = emptySet()
        val changed = offset != IntOffset.Zero || placementMode == PlacementMode.Paste ||
            selectedStrokes != initialSelectedStrokes || selectedImages != initialSelectedImages
        if (!changed) {
            page.drawAreaPageCoordinates(finalZone)
            return null
        }

        // collect undo operations for strokes and images together, as a single change
        val operationList = mutableListOf<Operation>()

        if (!selectedStrokesCopy.isNullOrEmpty()) {
            val displacedStrokes = selectedStrokesCopy.map {
                offsetStroke(it, offset = offset.toOffset())
            }

            if (placementMode == PlacementMode.Move) {
                page.updateStrokes(displacedStrokes)
            } else {
                page.addStrokes(displacedStrokes)
            }

            // History (inverse of this change): undo a Move by restoring the pre-edit originals
            // in place (Update, not delete+add) — using the snapshot, since a resize already
            // mutated selectedStrokesCopy; undo a Paste by deleting the pasted strokes.
            operationList += if (placementMode == PlacementMode.Move)
                Operation.UpdateStroke(initialSelectedStrokes ?: selectedStrokesCopy)
            else
                Operation.DeleteStroke(displacedStrokes.map { it.id })
        }
        if (!selectedImagesCopy.isNullOrEmpty()) {
            log.i("Commit images to history.")

            val displacedImages = selectedImagesCopy.map {
                offsetImage(it, offset = offset.toOffset())
            }

            // Mirror the stroke path above: a Move updates the existing rows in place (same ids);
            // a Paste adds new rows (paste already assigned fresh ids upstream). The old code did
            // removeImages + addImage for Move, which delete-then-reinserted the same id via two
            // unordered coroutines and raced to a UNIQUE(Image.id) crash (P3).
            if (placementMode == PlacementMode.Move) {
                page.updateImages(displacedImages)
            } else {
                page.addImage(displacedImages)
            }

            // History (inverse): undo a Move by restoring the pre-edit originals in place
            // (Update, not delete+add — that's what raced to the UNIQUE crash) using the
            // snapshot, since a resize already mutated selectedImagesCopy; undo a Paste deletes.
            operationList += if (placementMode == PlacementMode.Move)
                Operation.UpdateImage(initialSelectedImages ?: selectedImagesCopy)
            else
                Operation.DeleteImage(displacedImages.map { it.id })
        }
        page.drawAreaPageCoordinates(finalZone)
        return operationList
    }

    fun applySelectionDisplaceAndCommit(page: PageView, history: History): Boolean {
        val operationList = applySelectionDisplace(page)
        if (operationList.isNullOrEmpty()) return false
        history.addOperationsToHistory(page.currentPageId, operationList)
        return true
    }

    fun deleteSelectionAndCommit(page: PageView, history: History) {
        val operationList = deleteSelection(page)
        history.addOperationsToHistory(page.currentPageId, operationList)
    }

    fun selectionToClipboard(scrollPos: Offset, context: Context): ClipboardContent {
        log.v("selectionToClipboard: scrollPos=$scrollPos, images=${selectedImages?.size}, strokes=${selectedStrokes?.size}")

        val strokes = selectedStrokes?.map {
            offsetStroke(it, offset = -scrollPos)
        }

        val images = selectedImages?.map {
            it.copy(x = it.x - scrollPos.x.toInt(), y = it.y - scrollPos.y.toInt())
        }

        selectedBitmap?.let {
            copyBitmapToClipboard(context, it)
        }
        return ClipboardContent(
            strokes = strokes ?: emptyList(), images = images ?: emptyList()
        )
    }
}
