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
import com.ethran.notable.editor.notebook.ShownPages
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import io.shipbook.shipbooksdk.ShipBook

/**
 * Makes the edits of ink on [pageView]'s pages, and undoes and redoes them ([UndoSteps]). It draws what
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
     * Makes [edit] as one step, with what it adds on the pages that belongs to ([ShownPages.placed]): any page
     * of the strip shown may be named for it. Returns the area of the screen it changed, for whoever posts only that.
     */
    @IgnorableReturnValue
    fun commit(edit: InkEdit): Rect = pageView.drawEdited(commitWithoutDrawing(edit))

    /** As [commit], but for the drawing: the next edit is about the same ink. Returns the edit as made. */
    fun commitWithoutDrawing(edit: InkEdit): InkEdit =
        make(edit.placed(pageView.shownPages::placed)).also { steps.add(pageView.undoScope, it) }

    /** As [commit], for a [stroke] just drawn: a word written quickly is undone at once. */
    fun commitDrawn(stroke: Stroke): Rect {
        val made = make(InkEdit(added = pageView.shownPages.placed(Ink(listOf(stroke)))))
        steps.addDrawn(pageView.undoScope, made, clock())
        return pageView.drawEdited(made)
    }

    /** Takes [edit] as a step of its own, without making or drawing it. */
    fun record(edit: InkEdit) = steps.add(pageView.undoScope, edit)

    /** Undoes the last step of what is shown, and scrolls a strip to it. Returns whether there was one. */
    fun undo(): Boolean =
        show(steps.undo(pageView.undoScope, pageView::shows, ::make), R.string.no_undo_to_perform)

    /** Makes the last step undone again, as [undo] does it. */
    fun redo(): Boolean =
        show(steps.redo(pageView.undoScope, pageView::shows, ::make), R.string.no_redo_to_perform)

    private fun make(edit: InkEdit): InkEdit = pageView.edit(edit).also { made ->
        log.d("On ${made.pageIds}: out ${made.removed.summary()}, in ${made.added.summary()}")
    }

    private fun show(made: InkEdit?, nothingLeft: Int): Boolean {
        if (made == null) appEventBus.tryEmit(AppEvent.ActionHint(pageView.context.getString(nothingLeft), 3000))
        else if (!pageView.reveal(made)) pageView.drawEdited(made)
        return made != null
    }

    private fun Ink.summary() = "${strokes.size} strokes and ${images.size} images"

    @AssistedFactory
    interface Factory {
        fun create(pageView: PageView): History
    }
}
