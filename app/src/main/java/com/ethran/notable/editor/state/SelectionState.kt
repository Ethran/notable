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
import com.ethran.notable.editor.notebook.ShownPage
import com.ethran.notable.editor.utils.imageBoundsInt
import com.ethran.notable.editor.utils.EpdRefreshArbiter
import com.ethran.notable.editor.utils.offsetImage
import com.ethran.notable.editor.utils.offsetStroke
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
 * All coordinate-based properties within this class are intended to be in the coordinates of page
 * [pageId], unless otherwise specified.
 *
 * @param onActiveChanged called synchronously, in the setter, whenever [isNonEmpty] changes. This
 * is the only writer of the editor's "selection active" flag, so the flag is never behind the
 * selection.
 */
class SelectionState(private val onActiveChanged: (Boolean) -> Unit = {}) {
    /** The page whose coordinates the selection or the open page cut is in. In a strip it may lie over others. */
    var pageId by mutableStateOf<String?>(null)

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
     * What the selection took off its pages to float here, as it is there: a resize changes only
     * [selectedImages]. They have it until it is put down, and are drawn without it ([liftedIds]). Empty for
     * ink that no page has yet, pasted or a copy.
     */
    var lifted = Ink()
        set(value) {
            field = value
            liftedIds = value.ids
        }

    /** The ids of [lifted]. */
    var liftedIds: Set<String> = emptySet()
        private set

    // Whether the selection was changed in more than its place.
    private var altered = false

    // TODO: Bitmap should be change, if scale changes.
    var selectedBitmap by mutableStateOf<Bitmap?>(null)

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
        pageId = null
        secondPageCut = null
        firstPageCut = null
        selectedBitmap = null
        selectionRect = null
        selectionDisplaceOffset = null
        releaseRefresh()
    }

    fun isNonEmpty(): Boolean {
        return !selectedStrokes.isNullOrEmpty() || !selectedImages.isNullOrEmpty()
    }

    /** Whether something is selected or a page cut is open. */
    val isSelecting: Boolean
        get() = isNonEmpty() || firstPageCut != null

    /** The page [pageId] as [view] shows it now, or null if nothing is selected and no page cut is open. */
    fun shownIn(view: PageView): ShownPage? = pageId?.let { view.shownPages[it] }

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

        val pageBounds = imageBoundsInt(selectedImagesCopy)

        // 1. Safe Bitmap Creation, before any state changes: a failure leaves the selection as it was.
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

        selectedImages = selectedImagesCopy
        altered = true
        // Adjust displacement offset by half the size change
        val sizeChange = selectedImagesCopy.firstOrNull()?.let { image ->
            IntOffset(
                x = (image.width * scale / 200), y = (image.height * scale / 200)
            )
        } ?: IntOffset.Zero

        // In page coordinates, as selectImagesAndStrokes sets it and SelectorBitmap expects it.
        selectionRect = pageBounds

        selectionDisplaceOffset = selectionDisplaceOffset?.let { it - sizeChange } ?: IntOffset.Zero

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

    /** The selection where it floats now. */
    private fun floating(): Ink {
        val offset = (selectionDisplaceOffset ?: IntOffset.Zero).toOffset()
        return Ink(
            selectedStrokes.orEmpty().map { offsetStroke(it, offset) },
            selectedImages.orEmpty().map { offsetImage(it, offset) },
        )
    }

    /** Deletes the selection, as a step of [history] that brings it back where it was. */
    fun deleteSelection(page: PageView, history: History) {
        log.v("deleteSelection: images=${selectedImages?.size}, strokes=${selectedStrokes?.size}")
        // A paste is on no page yet, so there is nothing to change.
        if (lifted.isEmpty) history.record(InkEdit(removed = page.shownPages.placed(floating())))
        else history.commit(InkEdit(removed = lifted))
        reset()
    }

    /** Puts the selection down, and has a copy of it float next to it. */
    fun duplicateSelection(page: PageView, history: History) {
        log.v("duplicateSelection")
        putDown(page, history)
        // what was selected stays where it was put; the copy is put down like a paste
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

    /** Puts the selection down where it floats, as a step of [history] if that changes anything, and ends it. */
    fun applySelectionDisplace(page: PageView, history: History) {
        log.v("applySelectionDisplace: offset=$selectionDisplaceOffset, paste=${lifted.isEmpty}")
        putDown(page, history)
        reset()
    }

    private fun putDown(page: PageView, history: History) {
        if (selectionRect == null) return
        val offset = selectionDisplaceOffset ?: return
        // Before anything is drawn: the pages show it again from now on.
        val taken = lifted.also { lifted = Ink() }
        if (offset == IntOffset.Zero && !altered && !taken.isEmpty) page.drawEdited(InkEdit(removed = taken))
        else history.commit(InkEdit(removed = taken, added = floating()))
    }

    fun selectionToClipboard(page: PageView, context: Context): ClipboardContent {
        val scrollPos = shownIn(page)?.viewport?.scroll ?: page.scroll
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
