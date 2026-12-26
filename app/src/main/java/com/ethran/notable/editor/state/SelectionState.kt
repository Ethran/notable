package com.ethran.notable.editor.state

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.IntOffset
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.utils.EpdRefreshArbiter

/**
 * Images and strokes that float over their page until they are put down. All in page coordinates. It never changes:
 * a move or a resize makes a new one.
 */
data class Selection(
    val images: List<Image>,
    val strokes: List<Stroke>,
    val mode: PlacementMode,
    /** The part of the page that [picture] shows, before [displacement]. */
    val bounds: Rect,
    /** The [images] and [strokes], drawn for the zoom they are shown at. */
    val picture: Bitmap,
    /** How far it was dragged. */
    val displacement: IntOffset = IntOffset.Zero,
    /** For [PlacementMode.Move]: the images as they were on the page, which undo puts back. */
    val originalImages: List<Image> = images,
    /** For [PlacementMode.Move]: the strokes as they were on the page, which undo puts back. */
    val originalStrokes: List<Stroke> = strokes,
) {
    /** The part of the page it covers now. */
    val place: Rect get() = Rect(bounds).apply { offset(displacement.x, displacement.y) }

    /** Only a single image can be resized. */
    val isResizable: Boolean get() = images.size == 1 && strokes.isEmpty()
}

/**
 * The open selection and the page cuts of the shown page. `SelectionController` opens and changes the selection.
 * Main thread only: composition reads it.
 *
 * @param onActiveChanged called synchronously whenever a selection opens or closes. This is the only
 * writer of the editor's "selection active" flag, so the flag is never behind the selection.
 */
class SelectionState(private val onActiveChanged: (Boolean) -> Unit = {}) {
    // In page coordinates.
    var firstPageCut by mutableStateOf<List<SimplePointF>?>(null)
    var secondPageCut by mutableStateOf<List<SimplePointF>?>(null)

    var selection by mutableStateOf<Selection?>(null)
        private set

    /** The ids of the ink taken off the page to float over it: the page is drawn without it. */
    var liftedIds: Set<String> = emptySet()
        private set

    // Keeps EPD animation mode on while a selection is open, so moving it stays on fast refresh.
    private var refreshHandle: EpdRefreshArbiter.Handle? = null

    /** Opens [new] in place of the selection open now, if any. */
    fun open(new: Selection) {
        // A page cut left open would take the next drag, and drop the selection with it.
        firstPageCut = null
        secondPageCut = null
        liftedIds = (new.images.map { it.id } + new.strokes.map { it.id }).toSet()
        if (refreshHandle == null) refreshHandle = EpdRefreshArbiter.acquire("selection")
        show(new)
    }

    /** Applies [change] to the open selection, if any. */
    fun update(change: (Selection) -> Selection) {
        selection = selection?.let(change)
    }

    /** From here on the page is drawn with the lifted ink again. The selection is still open. */
    fun returnInk() {
        liftedIds = emptySet()
    }

    /** Closes the selection without saving it, and the page cuts. */
    fun reset() {
        returnInk()
        firstPageCut = null
        secondPageCut = null
        show(null)
        refreshHandle?.release()
        refreshHandle = null
    }

    private fun show(new: Selection?) {
        val wasOpen = selection != null
        selection = new
        val isOpen = new != null
        if (isOpen != wasOpen) onActiveChanged(isOpen)
    }
}
