package com.ethran.notable.editor.state

import com.ethran.notable.data.InkEdit

private const val MAX_UNDO_STEPS = 20 // on each page
private const val MAX_PAGES = 3

// Strokes drawn less than this apart are undone together.
private const val GROUP_DRAWN_STROKES_MS = 150L

/**
 * The edits that can be undone and redone, kept as they were made. Each page has steps of its own, so undo never
 * puts one page's ink on another. Only the [MAX_PAGES] pages last edited or undone on keep theirs.
 */
internal class UndoSteps {
    private class PageSteps {
        val done = ArrayDeque<InkEdit>()
        val undone = ArrayDeque<InkEdit>()
    }

    // In access order, so the eldest entry is the page least recently used.
    private val pages = object : LinkedHashMap<String, PageSteps>(MAX_PAGES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PageSteps>) = size > MAX_PAGES
    }

    // The step of the strokes drawn last, and when the latest of them was.
    private var drawnLast: InkEdit? = null
    private var drawnAtMs = 0L

    /** Takes [edit], just made on [pageId], as its last step. What was undone there can't be redone any more. */
    fun add(pageId: String, edit: InkEdit) {
        if (edit.isEmpty) return
        val page = pages.getOrPut(pageId) { PageSteps() }
        page.done.addLast(edit)
        if (page.done.size > MAX_UNDO_STEPS) page.done.removeFirst()
        page.undone.clear()
    }

    /** As [add], for a stroke drawn at [nowMs]: with the one drawn just before it, a single step. */
    fun addDrawn(pageId: String, edit: InkEdit, nowMs: Long) {
        val done = pages.getOrPut(pageId) { PageSteps() }.done
        // After an undo or another edit, the last step isn't the one drawn last.
        val isJoined = done.isNotEmpty() && done.last() === drawnLast && nowMs - drawnAtMs < GROUP_DRAWN_STROKES_MS
        val step = if (isJoined) done.removeLast() + edit else edit
        add(pageId, step)
        drawnLast = step
        drawnAtMs = nowMs
    }

    /**
     * Undoes the last step of [pageId]: [make] makes the edit that does it, and returns it as made.
     * Returns that too, or null if there is nothing to undo.
     */
    fun undo(pageId: String, make: (InkEdit) -> InkEdit): InkEdit? = pages[pageId]?.run { move(done, undone, make) }

    /** Makes the step undone last on [pageId] again, as [undo] does it. */
    fun redo(pageId: String, make: (InkEdit) -> InkEdit): InkEdit? = pages[pageId]?.run { move(undone, done, make) }

    private fun move(from: ArrayDeque<InkEdit>, to: ArrayDeque<InkEdit>, make: (InkEdit) -> InkEdit): InkEdit? {
        while (true) {
            val step = from.removeLastOrNull() ?: return null
            val made = make(step.inverse)
            // The ink may have gone since, with a newer version of the page downloaded.
            if (made.isEmpty) continue
            to.addLast(made)
            return made
        }
    }
}
