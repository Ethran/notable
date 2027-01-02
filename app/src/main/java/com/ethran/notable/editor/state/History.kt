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
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject

/**
 * Makes the edits of the page [pageView] shows, and undoes and redoes them ([UndoSteps]). It draws what
 * it changes into the view; the caller posts that to the screen, once for each gesture.
 */
@MainThread
class History @AssistedInject constructor(
    @Assisted private val pageView: PageView,
    private val appEventBus: AppEventBus,
) {
    private val steps = UndoSteps()

    // The time a stroke is drawn at; tests replace it.
    internal var clock: () -> Long = SystemClock::uptimeMillis

    /** Makes [edit] as one step. Returns the area of the screen it changed. */
    @IgnorableReturnValue
    fun commit(edit: PageEdit): Rect = pageView.drawEdit(commitWithoutDrawing(edit))

    /** As [commit], for when the screen needs no more than the caller draws. Returns the edit as applied. */
    @IgnorableReturnValue
    fun commitWithoutDrawing(edit: PageEdit): PageEdit =
        pageView.applyEdit(edit).also { steps.add(pageView.currentPageId, it) }

    /** As [commit], for a [stroke] just drawn: a word written quickly is undone at once. */
    fun commitStroke(stroke: Stroke): Rect {
        val applied = pageView.applyEdit(PageEdit(added = PageContent(listOf(stroke))))
        steps.addStroke(pageView.currentPageId, applied, clock())
        return pageView.drawEdit(applied)
    }

    /**
     * Erases [content] that the stroke [scribble] was drawn over. The first undo brings back both, the second takes the
     * scribble away again: two steps, as if it had been drawn and then erased with [content]. It never was on the page.
     * Returns the area of the screen that changed.
     */
    fun commitScribble(scribble: Stroke, content: PageContent): Rect {
        val applied = pageView.applyEdit(PageEdit(removed = content))
        val scribbled = PageContent(listOf(scribble))
        record(PageEdit(added = scribbled))
        record(applied + PageEdit(removed = scribbled))
        return pageView.drawEdit(applied)
    }

    /** Takes [edit] as a step of its own, without making or drawing it. */
    fun record(edit: PageEdit) = steps.add(pageView.currentPageId, edit)

    /**
     * Undoes the last step on the page shown, or says that there is none. Returns the area of the
     * screen it changed, or null.
     */
    fun undo(): Rect? = move(R.string.no_undo_to_perform, steps::undo)

    /** Makes the last step undone again, as [undo] does it. */
    fun redo(): Rect? = move(R.string.no_redo_to_perform, steps::redo)

    private fun move(emptyMessage: Int, step: (pageId: String, applyEdit: (PageEdit) -> PageEdit) -> PageEdit?): Rect? {
        // A step reads and writes the page's content, so that has to be loaded.
        if (!pageView.isPageDataLoaded) return null
        val applied = step(pageView.currentPageId, pageView::applyEdit)
        if (applied == null) appEventBus.tryEmit(AppEvent.ActionHint(pageView.context.getString(emptyMessage), 3000))
        return applied?.let(pageView::drawEdit)
    }

    @AssistedFactory
    interface Factory {
        fun create(pageView: PageView): History
    }
}
