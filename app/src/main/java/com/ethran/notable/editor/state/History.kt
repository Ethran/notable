package com.ethran.notable.editor.state

import android.graphics.Rect
import android.os.SystemClock
import androidx.annotation.MainThread
import androidx.annotation.StringRes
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
 *
 * Every edit of what is shown goes through here, so none is made while that is [read-only][PageView.isReadOnly].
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
     * Makes [edit] as one step, with what it adds on the pages that belongs to ([ShownPages.assignToPages]): any page of
     * the strip shown may be named for it. Returns the area of the screen it changed.
     */
    @IgnorableReturnValue
    fun commit(edit: PageEdit): Rect = pageView.drawEdit(commitWithoutDrawing(edit))

    /** As [commit], for when the screen needs no more than the caller draws. Returns the edit as applied. */
    @IgnorableReturnValue
    fun commitWithoutDrawing(edit: PageEdit): PageEdit =
        applyEdit(edit).also { steps.add(pageView.undoScope, it) }

    /** Whether the page can't be changed now. Says so to the user then: for a command to ask before it does anything. */
    fun refusesEdits(): Boolean {
        showHint(pageView.readOnlyReason ?: return false)
        return true
    }

    // Whoever edits asks first whether the page takes it. Nothing is made of an edit that comes all the same.
    private fun applyEdit(edit: PageEdit): PageEdit {
        if (!pageView.isReadOnly) return pageView.applyEdit(edit.copy(added = pageView.shownPages.assignToPages(edit.added)))
        log.e("Edit dropped, page ${pageView.currentPageId} is read-only")
        return PageEdit()
    }

    /** As [commit], for a [stroke] just drawn: a word written quickly is undone at once. */
    fun commitStroke(stroke: Stroke): Rect {
        val applied = applyEdit(PageEdit(added = PageContent(listOf(stroke))))
        steps.addStroke(pageView.undoScope, applied, clock())
        return pageView.drawEdit(applied)
    }

    /**
     * Erases [content] that the stroke [scribble] was drawn over. The first undo brings back both, the second takes the
     * scribble away again: two steps, as if it had been drawn and then erased with [content]. It never was on the page.
     * Returns the area of the screen that changed.
     */
    fun commitScribble(scribble: Stroke, content: PageContent): Rect {
        val applied = applyEdit(PageEdit(removed = content))
        if (applied.isEmpty) return Rect()
        val scribbled = pageView.shownPages.assignToPages(PageContent(listOf(scribble)))
        record(PageEdit(added = scribbled))
        record(applied + PageEdit(removed = scribbled))
        return pageView.drawEdit(applied)
    }

    /** Takes [edit] as a step of its own, without making or drawing it. */
    fun record(edit: PageEdit) = steps.add(pageView.undoScope, edit)

    /**
     * Undoes the last step on the page or strip shown, or says that there is none. Returns the area of the
     * screen it changed, or null.
     */
    fun undo(): Rect? = move(R.string.no_undo_to_perform, steps::undo)

    /** Makes the last step undone again, as [undo] does it. */
    fun redo(): Rect? = move(R.string.no_redo_to_perform, steps::redo)

    private fun move(emptyMessage: Int, step: (scope: String, applyEdit: (PageEdit) -> PageEdit) -> PageEdit?): Rect? {
        // A step reads and writes the page's content, which is missing also once its load has failed.
        if (refusesEdits() || !pageView.isPageDataLoaded) return null
        val applied = step(pageView.undoScope, ::applyStep)
        if (applied == null) showHint(emptyMessage)
        return applied?.let(pageView::showEdit)
    }

    /** Makes [edit], unless a page it is on was deleted: what it takes from one page might have no place to go then. */
    private fun applyStep(edit: PageEdit): PageEdit =
        if (edit.pageIds.all(pageView::shows)) pageView.applyEdit(edit) else PageEdit()

    private fun showHint(@StringRes text: Int) {
        appEventBus.tryEmit(AppEvent.ActionHint(pageView.context.getString(text), 3000))
    }

    @AssistedFactory
    interface Factory {
        fun create(pageView: PageView): History
    }
}
