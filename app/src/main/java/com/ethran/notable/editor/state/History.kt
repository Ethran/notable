package com.ethran.notable.editor.state

import android.graphics.Rect
import android.os.SystemClock
import androidx.annotation.MainThread
import com.ethran.notable.R
import com.ethran.notable.data.Ink
import com.ethran.notable.data.InkEdit
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.events.AppEvent
import com.ethran.notable.data.events.AppEventBus
import com.ethran.notable.editor.PageView
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject

/**
 * Makes the edits of ink on the page [pageView] shows, and undoes and redoes them ([UndoSteps]). It draws what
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
    fun commit(edit: InkEdit): Rect = pageView.drawEdited(commitWithoutDrawing(edit))

    /** As [commit], for when the screen needs no more than the caller draws. Returns the edit as made. */
    @IgnorableReturnValue
    fun commitWithoutDrawing(edit: InkEdit): InkEdit =
        pageView.edit(edit).also { steps.add(pageView.currentPageId, it) }

    /** As [commit], for a [stroke] just drawn: a word written quickly is undone at once. */
    fun commitDrawn(stroke: Stroke): Rect {
        val made = pageView.edit(InkEdit(added = Ink(listOf(stroke))))
        steps.addDrawn(pageView.currentPageId, made, clock())
        return pageView.drawEdited(made)
    }

    /**
     * Erases [ink] that the stroke [scribble] was drawn over. The first undo brings back both, the second takes the
     * scribble away again: two steps, as if it had been drawn and then erased with the ink. It never was on the page.
     * Returns the area of the screen that changed.
     */
    fun commitScribble(scribble: Stroke, ink: Ink): Rect {
        val made = pageView.edit(InkEdit(removed = ink))
        val drawn = Ink(listOf(scribble))
        record(InkEdit(added = drawn))
        record(made + InkEdit(removed = drawn))
        return pageView.drawEdited(made)
    }

    /** Takes [edit] as a step of its own, without making or drawing it. */
    fun record(edit: InkEdit) = steps.add(pageView.currentPageId, edit)

    /** Undoes the last step on the page shown, or says that there is none. Returns whether anything changed. */
    fun undo(): Boolean = move(R.string.no_undo_to_perform, steps::undo)

    /** Makes the last step undone again, as [undo] does it. */
    fun redo(): Boolean = move(R.string.no_redo_to_perform, steps::redo)

    private fun move(nothingLeft: Int, step: (pageId: String, make: (InkEdit) -> InkEdit) -> InkEdit?): Boolean {
        // A step reads and writes the page's ink, so that has to be loaded.
        if (!pageView.isPageDataLoaded) return false
        val made = step(pageView.currentPageId, pageView::edit)
        if (made == null) appEventBus.tryEmit(AppEvent.ActionHint(pageView.context.getString(nothingLeft), 3000))
        else pageView.drawEdited(made)
        return made != null
    }

    @AssistedFactory
    interface Factory {
        fun create(pageView: PageView): History
    }
}
