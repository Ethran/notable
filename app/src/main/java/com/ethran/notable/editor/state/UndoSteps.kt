package com.ethran.notable.editor.state

import com.ethran.notable.data.PageEdit

// How many edits of a page can be undone, or of a strip, whose pages share them.
private const val MAX_UNDO_STEPS = 60
private const val MAX_SCOPES = 3

// Strokes drawn less than this apart are undone together.
private const val GROUP_DRAWN_STROKES_MS = 150L

/**
 * The edits that can be undone and redone, kept as they were made. An edit is one step, on however many
 * pages. Each scope has a line of steps of its own: a page by itself, or a notebook's strip with all its
 * pages. Only the [MAX_SCOPES] scopes last edited or undone in keep theirs.
 */
internal class UndoSteps {
    private class Line {
        val done = ArrayDeque<PageEdit>()
        val undone = ArrayDeque<PageEdit>()
    }

    // In access order, so the eldest entry is the one least recently used.
    private val lines = object : LinkedHashMap<String, Line>(MAX_SCOPES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Line>) = size > MAX_SCOPES
    }

    // The step of the strokes drawn last, and when the latest of them was.
    private var lastStrokeStep: PageEdit? = null
    private var lastStrokeAtMs = 0L

    /** Takes [edit], just made, as the last step of [scope]. What was undone there can't be redone any more. */
    fun add(scope: String, edit: PageEdit) {
        if (edit.isEmpty) return
        val line = lines.getOrPut(scope) { Line() }
        line.done.addLast(edit)
        if (line.done.size > MAX_UNDO_STEPS) line.done.removeFirst()
        line.undone.clear()
    }

    /** As [add], for a stroke drawn at [nowMs]: with the one drawn just before it, a single step. */
    fun addStroke(scope: String, edit: PageEdit, nowMs: Long) {
        val done = lines.getOrPut(scope) { Line() }.done
        // After an undo or another edit, the last step isn't the one drawn last.
        val isJoined = done.isNotEmpty() && done.last() === lastStrokeStep && nowMs - lastStrokeAtMs < GROUP_DRAWN_STROKES_MS
        val step = if (isJoined) done.removeLast() + edit else edit
        add(scope, step)
        lastStrokeStep = step
        lastStrokeAtMs = nowMs
    }

    /**
     * Undoes the last step of [scope]: [applyEdit] applies the edit that does it, and returns it as applied. A step
     * with ink on a page that [exists] no more is over, as it would take the ink from one page and have
     * nowhere to put it, and with it are those before it: they may be about the same ink, where it was
     * then. Returns the edit made, or null if there is nothing to undo.
     */
    fun undo(scope: String, exists: (pageId: String) -> Boolean, applyEdit: (PageEdit) -> PageEdit): PageEdit? =
        lines[scope]?.run { move(done, undone, exists, applyEdit) }

    /** Makes the step undone last in [scope] again, as [undo] does it. */
    fun redo(scope: String, exists: (pageId: String) -> Boolean, applyEdit: (PageEdit) -> PageEdit): PageEdit? =
        lines[scope]?.run { move(undone, done, exists, applyEdit) }

    private fun move(
        from: ArrayDeque<PageEdit>, to: ArrayDeque<PageEdit>,
        exists: (pageId: String) -> Boolean, applyEdit: (PageEdit) -> PageEdit,
    ): PageEdit? {
        while (true) {
            val step = from.removeLastOrNull() ?: return null
            if (!step.pageIds.all(exists)) {
                from.clear()
                return null
            }
            val applied = applyEdit(step.inverse)
            // The content may have gone since, with a newer version of the page downloaded.
            if (applied.isEmpty) continue
            to.addLast(applied)
            return applied
        }
    }
}
