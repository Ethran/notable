package com.ethran.notable.editor.state

import com.ethran.notable.data.PageEdit

private const val MAX_UNDO_STEPS = 60 // in each scope
private const val MAX_SCOPES = 3

// Strokes drawn less than this apart are undone together.
private const val GROUP_DRAWN_STROKES_MS = 150L

/**
 * The edits that can be undone and redone, kept as they were made. Each scope has steps of its own: a page shown by
 * itself, or a strip with all its pages. Only the [MAX_SCOPES] scopes last edited or undone in keep theirs.
 */
internal class UndoSteps {
    private class ScopeSteps {
        val done = ArrayDeque<PageEdit>()
        val undone = ArrayDeque<PageEdit>()
    }

    // In access order, so the eldest entry is the scope least recently used.
    private val scopes = object : LinkedHashMap<String, ScopeSteps>(MAX_SCOPES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ScopeSteps>) = size > MAX_SCOPES
    }

    // The step of the strokes drawn last, and when the latest of them was.
    private var lastStrokeStep: PageEdit? = null
    private var lastStrokeAtMs = 0L

    /** Takes [edit], just made in [scope], as its last step. What was undone there can't be redone any more. */
    fun add(scope: String, edit: PageEdit) {
        if (edit.isEmpty) return
        val steps = scopes.getOrPut(scope) { ScopeSteps() }
        steps.done.addLast(edit)
        if (steps.done.size > MAX_UNDO_STEPS) steps.done.removeFirst()
        steps.undone.clear()
    }

    /** As [add], for a stroke drawn at [nowMs]: with the one drawn just before it, a single step. */
    fun addStroke(scope: String, edit: PageEdit, nowMs: Long) {
        val done = scopes.getOrPut(scope) { ScopeSteps() }.done
        // After an undo or another edit, the last step isn't the one drawn last.
        val isJoined = done.isNotEmpty() && done.last() === lastStrokeStep && nowMs - lastStrokeAtMs < GROUP_DRAWN_STROKES_MS
        val step = if (isJoined) done.removeLast() + edit else edit
        add(scope, step)
        lastStrokeStep = step
        lastStrokeAtMs = nowMs
    }

    /**
     * Undoes the last step of [scope]: [applyEdit] applies the edit that does it, and returns it as applied.
     * Returns that too, or null if there is nothing to undo.
     */
    fun undo(scope: String, applyEdit: (PageEdit) -> PageEdit): PageEdit? = scopes[scope]?.run { move(done, undone, applyEdit) }

    /** Makes the step undone last in [scope] again, as [undo] does it. */
    fun redo(scope: String, applyEdit: (PageEdit) -> PageEdit): PageEdit? = scopes[scope]?.run { move(undone, done, applyEdit) }

    private fun move(from: ArrayDeque<PageEdit>, to: ArrayDeque<PageEdit>, applyEdit: (PageEdit) -> PageEdit): PageEdit? {
        while (true) {
            val step = from.removeLastOrNull() ?: return null
            val applied = applyEdit(step.inverse)
            // The content may have gone since, with a newer version of the page downloaded, or with a page deleted.
            if (applied.isEmpty) continue
            to.addLast(applied)
            return applied
        }
    }
}
