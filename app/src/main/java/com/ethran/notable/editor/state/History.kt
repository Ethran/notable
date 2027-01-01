package com.ethran.notable.editor.state

import android.graphics.Rect
import android.os.SystemClock
import androidx.annotation.MainThread
import com.ethran.notable.R
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.PageEdit
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.events.AppEvent
import com.ethran.notable.data.events.AppEventBus
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.notebook.ShownPages
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import io.shipbook.shipbooksdk.ShipBook

/**
 * Makes the edits of the pages [pageView] shows, and undoes and redoes them ([UndoSteps]). It draws what
 * it changes into the view; the caller posts that to the screen, once for each gesture.
 */
@MainThread
class History @AssistedInject constructor(
    @Assisted private val pageView: PageView,
    private val appEventBus: AppEventBus,
) {
    private val log = ShipBook.getLogger("History")
    private val steps = UndoSteps()

    // The time a stroke is drawn at; tests replace it.
    internal var clock: () -> Long = SystemClock::uptimeMillis

    /**
     * Makes [edit] as one step, with what it adds on the pages that belongs to ([ShownPages.assignToPages]): any page
     * of the strip shown may be named for it. Returns the area of the screen it changed, for whoever posts only that.
     */
    @IgnorableReturnValue
    fun commit(edit: PageEdit): Rect = pageView.drawEdit(commitWithoutDrawing(edit))

    /** As [commit], for when the screen needs no more than the caller draws. Returns the edit as applied. */
    @IgnorableReturnValue
    fun commitWithoutDrawing(edit: PageEdit): PageEdit =
        applyEdit(edit.assignAdded(pageView.shownPages::assignToPages)).also { steps.add(pageView.undoScope, it) }

    /** As [commit], for a [stroke] just drawn: a word written quickly is undone at once. */
    fun commitStroke(stroke: Stroke): Rect {
        val applied = applyEdit(PageEdit(added = pageView.shownPages.assignToPages(PageContent(listOf(stroke)))))
        steps.addStroke(pageView.undoScope, applied, clock())
        return pageView.drawEdit(applied)
    }

    /**
     * Erases [content] that the stroke [scribble] was drawn over. The first undo brings back both, the second takes the
     * scribble away again: two steps, as if it had been drawn and then erased with [content]. It never was on a page.
     * Returns the area of the screen that changed.
     */
    fun commitScribble(scribble: Stroke, content: PageContent): Rect {
        val applied = applyEdit(PageEdit(removed = content))
        val scribbled = pageView.shownPages.assignToPages(PageContent(listOf(scribble)))
        record(PageEdit(added = scribbled))
        record(applied + PageEdit(removed = scribbled))
        return pageView.drawEdit(applied)
    }

    /** Takes [edit] as a step of its own, without making or drawing it. */
    fun record(edit: PageEdit) = steps.add(pageView.undoScope, edit)

    /**
     * Undoes the last step of what is shown, and scrolls a strip to it, or says that there is none. Returns
     * whether anything changed.
     */
    fun undo(): Boolean = move(R.string.no_undo_to_perform, steps::undo)

    /** Makes the last step undone again, as [undo] does it. */
    fun redo(): Boolean = move(R.string.no_redo_to_perform, steps::redo)

    private fun applyEdit(edit: PageEdit): PageEdit = pageView.applyEdit(edit).also { applied ->
        log.d("On ${applied.pageIds}: out ${applied.removed.summary()}, in ${applied.added.summary()}")
    }

    private fun move(
        emptyMessage: Int,
        step: (scope: String, exists: (pageId: String) -> Boolean, applyEdit: (PageEdit) -> PageEdit) -> PageEdit?,
    ): Boolean {
        // A step reads and writes the page's content, so that has to be loaded.
        if (!pageView.isDrawable) return false
        val applied = step(pageView.undoScope, pageView::shows, ::applyEdit)
        if (applied == null) appEventBus.tryEmit(AppEvent.ActionHint(pageView.context.getString(emptyMessage), 3000))
        else if (!pageView.scrollToEdit(applied)) pageView.drawEdit(applied)
        return applied != null
    }

    private fun PageContent.summary() = "${strokes.size} strokes and ${images.size} images"

    @AssistedFactory
    interface Factory {
        fun create(pageView: PageView): History
    }
}
