package com.ethran.notable.editor.state

import com.ethran.notable.data.Ink
import com.ethran.notable.data.InkEdit
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.utils.Pen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UndoStepsTest {
    private val steps = UndoSteps()
    private val pages = mutableSetOf("A", "B", "C", "D")

    private fun ink(vararg ids: String, page: String = "A") = Ink(ids.map {
        Stroke(id = it, size = 1f, pen = Pen.BALLPEN, top = 0f, bottom = 1f, left = 0f, right = 1f, points = emptyList(), pageId = page)
    })

    private fun drawn(vararg ids: String, page: String = "A") = InkEdit(added = ink(*ids, page = page))

    // Every edit is made as asked for. What went and what came, by id.
    private fun undo(scope: String = "strip") = steps.undo(scope, pages::contains) { it }.said()
    private fun redo(scope: String = "strip") = steps.redo(scope, pages::contains) { it }.said()
    private fun InkEdit?.said() = this?.run {
        removed.strokes.joinToString("") { "-${it.id}" } + added.strokes.joinToString("") { "+${it.id}" }
    }

    @Test
    fun `steps are undone last first and redone in the order they were made`() {
        steps.add("strip", drawn("1"))
        steps.add("strip", InkEdit(removed = ink("1"), added = ink("2", page = "B")))
        assertEquals(listOf("-2+1", "-1", null), List(3) { undo() })
        assertEquals(listOf("+1", "-1+2", null), List(3) { redo() })
        undo()
        steps.add("strip", drawn("3"))
        assertNull("a new edit ends the redoing", redo())
    }

    @Test
    fun `strokes drawn one right after the other are one step, but not over an edit in between`() {
        steps.addDrawn("strip", drawn("1"), nowMs = 0)
        steps.addDrawn("strip", drawn("2", page = "B"), nowMs = 100)
        steps.addDrawn("strip", drawn("3"), nowMs = 240)
        steps.addDrawn("strip", drawn("4"), nowMs = 1000)
        steps.add("strip", InkEdit(removed = ink("1")))
        steps.addDrawn("strip", drawn("5"), nowMs = 1010)
        assertEquals(listOf("-5", "+1", "-4", "-1-2-3", null), List(5) { undo() })
    }

    /** Undoing the first move here would bring the ink back where it began, though it is on the last page still. */
    @Test
    fun `a step with ink on a page that is gone is over, and those before it`() {
        for ((id, from, to) in listOf(Triple(1, "A", "B"), Triple(2, "B", "C"), Triple(3, "C", "D")))
            steps.add("strip", InkEdit(removed = ink("$id", page = from), added = ink("${id + 1}", page = to)))
        steps.add("strip", drawn("5"))
        pages -= "C"
        assertEquals(listOf("-5", null, null), List(3) { undo() })
        assertEquals(listOf("+5", null), List(2) { redo() })
    }

    @Test
    fun `only what was edited last keeps its steps, each apart from the others`() {
        for (scope in listOf("A", "B", "C")) steps.add(scope, drawn("1", page = scope))
        assertEquals("-1", undo("A"))
        steps.add("D", drawn("1", page = "D"))
        assertNull("the one used longest ago", undo("B"))
        assertEquals("+1", redo("A"))
        assertEquals("-1", undo("C"))
    }
}
