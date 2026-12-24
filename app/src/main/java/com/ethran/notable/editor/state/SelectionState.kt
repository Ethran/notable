package com.ethran.notable.editor.state

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.toOffset
import androidx.core.graphics.createBitmap
import com.ethran.notable.data.Ink
import com.ethran.notable.data.InkEdit
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.drawing.drawImage
import com.ethran.notable.editor.utils.imageBoundsInt
import com.ethran.notable.editor.utils.EpdRefreshArbiter
import com.ethran.notable.editor.utils.offsetImage
import com.ethran.notable.editor.utils.offsetStroke
import com.ethran.notable.editor.utils.strokeBounds
import com.ethran.notable.io.copyBitmapToClipboard
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.DomainError
import com.ethran.notable.utils.onError
import com.ethran.notable.utils.plus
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

    /**
     * What the selection took off its page to float here, as it is there: a resize changes only
     * [selectedImages]. Empty for ink that no page has yet, pasted or a copy.
     */
    var lifted = Ink()

    // Whether the selection was changed in more than its place.
    private var altered = false

    // TODO: Bitmap should be change, if scale changes.
    var selectedBitmap by mutableStateOf<Bitmap?>(null)

    var selectionStartOffset by mutableStateOf<IntOffset?>(null)
    var selectionDisplaceOffset by mutableStateOf<IntOffset?>(null)
    var selectionRect by mutableStateOf<Rect?>(null)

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
        lifted = Ink()
        altered = false
        secondPageCut = null
        firstPageCut = null
        selectedBitmap = null
        selectionRect = null
        selectionStartOffset = null
        selectionDisplaceOffset = null
        releaseRefresh()
    }

    fun isNonEmpty(): Boolean {
        return !selectedStrokes.isNullOrEmpty() || !selectedImages.isNullOrEmpty()
    }

    /**
     * Whether something is selected or a page cut is open. Either belongs to the page it began on, so
     * in a strip that page keeps the focus.
     */
    val isSelecting: Boolean
        get() = isNonEmpty() || firstPageCut != null

    fun isResizable(): Boolean {
        return selectedImages?.count() == 1 && selectedStrokes.isNullOrEmpty()
    }

    fun resizeImages(scale: Int, page: PageView): AppResult<Unit, DomainError> {
        log.v("resizeImages: scale=$scale")

        val selectedImagesCopy = selectedImages?.map { image ->
            image.copy(
                height = image.height + (image.height * scale / 100),
                width = image.width + (image.width * scale / 100)
            )
        }

        if (selectedImagesCopy.isNullOrEmpty()) {
            return AppResult.Error(DomainError.UnexpectedState("No images selected for resizing."))
        }

        selectedImages = selectedImagesCopy
        altered = true
        // Adjust displacement offset by half the size change
        val sizeChange = selectedImagesCopy.firstOrNull()?.let { image ->
            IntOffset(
                x = (image.width * scale / 200), y = (image.height * scale / 200)
            )
        } ?: IntOffset.Zero

        val pageBounds = imageBoundsInt(selectedImagesCopy)
        // selectionRect must be in PAGE coordinates (as set by selectImagesAndStrokes and expected
        // by SelectorBitmap + applySelectionDisplace's drawAreaPageCoordinates). Storing screen
        // coords here mis-transformed the commit redraw zone, so after a resize the image's bounds
        // no longer intersected the redraw area and it wasn't repainted — it vanished until
        // re-selected.
        selectionRect = pageBounds

        selectionDisplaceOffset = selectionDisplaceOffset?.let { it - sizeChange } ?: IntOffset.Zero

        // 1. Safe Bitmap Creation
        val selectedBitmapNew = try {
            // createBitmap can throw IllegalArgumentException if width/height <= 0
            // or OutOfMemoryError if the scale is massive.
            createBitmap(pageBounds.width(), pageBounds.height())
        } catch (e: Exception) {
            log.e("Failed to create resized bitmap", e)
            return AppResult.Error(DomainError.DrawingError("Failed to allocate memory for resized image."))
        } catch (e: OutOfMemoryError) {
            log.e("OOM on resized bitmap", e)
            return AppResult.Error(DomainError.DrawingError("Image is too large to resize."))
        }

        val selectedCanvas = Canvas(selectedBitmapNew)

        // 2. The Accumulator
        var accumulatedError: DomainError? = null

        // 3. The Loop
        selectedImagesCopy.forEach { image ->
            drawImage(
                page.context, selectedCanvas, image, Offset(-image.x.toFloat(), -image.y.toFloat())
            ).onError { error ->
                accumulatedError = accumulatedError?.let { it + error } ?: error
            }
        }

        // 4. Final State Update & Return
        selectedBitmap = selectedBitmapNew

        return accumulatedError?.let { AppResult.Error(it) } ?: AppResult.Success(Unit)
    }

    @Suppress("UNUSED_PARAMETER")
    fun resizeStrokes(scale: Int, scope: CoroutineScope, page: PageView) {
        log.v("resizeStrokes: scale=$scale")
        //TODO: implement this
    }

    /** The selection where it floats now, [shift] further down, in page coordinates. */
    private fun floating(shift: Int = 0): Ink {
        val offset = ((selectionDisplaceOffset ?: IntOffset.Zero) + IntOffset(0, shift)).toOffset()
        return Ink(
            selectedStrokes.orEmpty().map { offsetStroke(it, offset) },
            selectedImages.orEmpty().map { offsetImage(it, offset) },
        )
    }

    /** Deletes the selection, as a step of [history] that brings it back where it was. */
    fun deleteSelection(history: History) {
        log.v("deleteSelection: images=${selectedImages?.size}, strokes=${selectedStrokes?.size}")
        // A paste is on no page yet, so there is nothing to change.
        if (lifted.isEmpty) history.record(InkEdit(removed = floating()))
        else history.commit(InkEdit(removed = lifted))
        reset()
    }

    fun duplicateSelection() {
        log.v("duplicateSelection")
        // what was selected stays on its page; the copy is put down like a paste
        lifted = Ink()
        altered = false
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

    /** Puts the selection down where it floats, as a step of [history]; none if that changes nothing. */
    fun applySelectionDisplace(page: PageView, history: History) {
        log.v("applySelectionDisplace: offset=$selectionDisplaceOffset, paste=${lifted.isEmpty}")
        if (selectionRect == null) return
        val offset = selectionDisplaceOffset ?: return
        if (offset == IntOffset.Zero && !altered && !lifted.isEmpty) {
            // Only back onto the screen.
            page.drawEdited(InkEdit(removed = lifted))
            return
        }
        // Put down further away in a strip than its page's ink shows, it would vanish.
        val ink = floating()
        val bounds = Rect()
        if (ink.images.isNotEmpty()) bounds.union(imageBoundsInt(ink.images))
        if (ink.strokes.isNotEmpty()) bounds.union(strokeBounds(ink.strokes))
        val shift = page.shiftToShow(bounds)
        history.commit(InkEdit.move(lifted, if (shift == 0) ink else floating(shift)))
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
