package com.ethran.notable.editor.state

import com.ethran.notable.data.InkEdit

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
        val done = ArrayDeque<InkEdit>()
        val undone = ArrayDeque<InkEdit>()
    }

    // In access order, so the eldest entry is the one least recently used.
    private val lines = object : LinkedHashMap<String, Line>(MAX_SCOPES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Line>) = size > MAX_SCOPES
    }

    // The step of the strokes drawn last, and when the latest of them was.
    private var drawnLast: InkEdit? = null
    private var drawnAtMs = 0L

    /** Takes [edit], just made, as the last step of [scope]. What was undone there can't be redone any more. */
    fun add(scope: String, edit: InkEdit) {
        if (edit.isEmpty) return
        val line = lines.getOrPut(scope) { Line() }
        line.done.addLast(edit)
        if (line.done.size > MAX_UNDO_STEPS) line.done.removeFirst()
        line.undone.clear()
    }

    /** As [add], for a stroke drawn at [nowMs]: with the one drawn just before it, a single step. */
    fun addDrawn(scope: String, edit: InkEdit, nowMs: Long) {
        val done = lines.getOrPut(scope) { Line() }.done
        // After an undo or another edit, the last step isn't the one drawn last.
        val isJoined = done.isNotEmpty() && done.last() === drawnLast && nowMs - drawnAtMs < GROUP_DRAWN_STROKES_MS
        val step = if (isJoined) done.removeLast() + edit else edit
        add(scope, step)
        drawnLast = step
        drawnAtMs = nowMs
    }

    /**
     * Undoes the last step of [scope]: [make] makes the edit that does it, and returns it as made. A step
     * with ink on a page that [exists] no more is over, as it would take the ink from one page and have
     * nowhere to put it, and with it are those before it: they may be about the same ink, where it was
     * then. Returns the edit made, or null if there is nothing to undo.
     */
    fun undo(scope: String, exists: (pageId: String) -> Boolean, make: (InkEdit) -> InkEdit): InkEdit? =
        lines[scope]?.run { move(done, undone, exists, make) }

    /** Makes the step undone last in [scope] again, as [undo] does it. */
    fun redo(scope: String, exists: (pageId: String) -> Boolean, make: (InkEdit) -> InkEdit): InkEdit? =
        lines[scope]?.run { move(undone, done, exists, make) }

    private fun move(
        from: ArrayDeque<InkEdit>, to: ArrayDeque<InkEdit>,
        exists: (pageId: String) -> Boolean, make: (InkEdit) -> InkEdit,
    ): InkEdit? {
        while (true) {
            val step = from.removeLastOrNull() ?: return null
            if (!step.pageIds.all(exists)) {
                from.clear()
                return null
            }
            val made = make(step.inverse)
            // The ink may have gone since, with a newer version of the page downloaded.
            if (made.isEmpty) continue
            to.addLast(made)
            return made
        }
    }
}
