package com.ethran.notable.editor.state

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.IntOffset
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.utils.EpdRefreshArbiter

/**
 * Strokes and images that float over the view until they are put down, in the coordinates of page [pageId]. In a
 * strip they may lie over other pages. A move or a resize makes a new one: don't change [bounds] or [picture] in place.
 */
data class Selection(
    val pageId: String,
    val content: PageContent,
    /**
     * The [content] as it is on its pages, which have it until the selection is put down, and are drawn without it.
     * Empty for what isn't on a page yet: a paste, a copy or a new photo.
     */
    val lifted: PageContent,
    /** The part of the page that [picture] shows, before [displacement]. */
    val bounds: Rect,
    /** The [content], drawn for the zoom it is shown at. */
    val picture: Bitmap,
    /** Whether [picture] has all images of the [content]. If not, they weren't read when it was drawn, or can't be. */
    val isPictureWhole: Boolean,
    /** How far it has moved from [bounds]. */
    val displacement: IntOffset = IntOffset.Zero,
    val isResized: Boolean = false,
) {
    /** Where it is now: [bounds] moved by [displacement]. */
    val movedBounds: Rect get() = Rect(bounds).apply { offset(displacement.x, displacement.y) }

    /** Whether putting it down changes a page. */
    val isChanged: Boolean get() = lifted.isEmpty || isResized || displacement != IntOffset.Zero

    /** Only a single image can be resized. */
    val isResizable: Boolean get() = content.images.size == 1 && content.strokes.isEmpty()
}

/**
 * The open selection and the page cuts of what is shown. `SelectionController` opens and changes the selection.
 * Main thread only: composition reads it.
 *
 * @param onActiveChanged called synchronously whenever a selection opens or closes. This is the only
 * writer of the editor's "selection active" flag, so the flag is never behind the selection.
 */
class SelectionState(private val onActiveChanged: (Boolean) -> Unit = {}) {
    // A page cut is a lasso line across the whole page, here in the coordinates of page [cutPageId]. Panning moves what
    // lies below the first one; a second one selects what lies between them.
    var cutPageId: String? = null
    var firstPageCut by mutableStateOf<List<SimplePointF>?>(null)
    var secondPageCut by mutableStateOf<List<SimplePointF>?>(null)

    var selection by mutableStateOf<Selection?>(null)
        private set

    /** The ids of the ink taken off its pages to float over them: they are drawn without it. */
    var liftedIds: Set<String> = emptySet()
        private set

    // Keeps EPD animation mode on while a selection is open, so moving it stays on fast refresh.
    private var refreshHandle: EpdRefreshArbiter.Handle? = null

    /** Opens [new] in place of the selection open now, if any. */
    fun open(new: Selection) {
        // A page cut left open would take the next drag, and drop the selection with it.
        closePageCuts()
        liftedIds = new.lifted.ids
        if (refreshHandle == null) refreshHandle = EpdRefreshArbiter.acquire("selection")
        show(new)
    }

    /** Applies [change] to the open selection, if any. */
    fun update(change: (Selection) -> Selection) {
        selection = selection?.let(change)
    }

    /** From here on the pages are drawn with what was lifted again. The selection is still open. */
    fun returnLifted() {
        liftedIds = emptySet()
    }

    /** Closes the selection and the page cuts. Saves nothing. */
    fun reset() {
        returnLifted()
        closePageCuts()
        show(null)
        refreshHandle?.release()
        refreshHandle = null
    }

    private fun closePageCuts() {
        cutPageId = null
        firstPageCut = null
        secondPageCut = null
    }

    private fun show(new: Selection?) {
        val wasOpen = selection != null
        selection = new
        val isOpen = new != null
        if (isOpen != wasOpen) onActiveChanged(isOpen)
    }
}
