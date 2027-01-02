package com.ethran.notable.editor.state

import com.ethran.notable.data.PageContent
import com.ethran.notable.data.PageEdit
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.toStrokePoints
import com.ethran.notable.editor.utils.Pen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UndoStepsTest {
    private val steps = UndoSteps()
    private val noPoints = emptyList<StrokePoint>().toStrokePoints()
    private val pages = mutableSetOf("A", "B", "C", "D")
    private val gone = mutableSetOf<String>()

    private fun content(vararg ids: String, page: String = "A") = PageContent(ids.map {
        Stroke(id = it, size = 1f, pen = Pen.BALLPEN, top = 0f, bottom = 1f, left = 0f, right = 1f, points = noPoints, pageId = page)
    })

    private fun drawn(vararg ids: String, page: String = "A") = PageEdit(added = content(*ids, page = page))

    // Makes every edit as asked for, but for the strokes that are gone. What went and what came, by id.
    private fun applyEdit(edit: PageEdit) = PageEdit(PageContent(edit.removed.strokes.filterNot { it.id in gone }), edit.added)
    private fun undo() = steps.undo("strip", pages::contains, ::applyEdit).describe()
    private fun redo() = steps.redo("strip", pages::contains, ::applyEdit).describe()
    private fun PageEdit?.describe() = this?.run {
        removed.strokes.joinToString("") { "-${it.id}" } + added.strokes.joinToString("") { "+${it.id}" }
    }

    @Test
    fun `steps are undone last first and redone in the order they were made`() {
        steps.add("strip", drawn("1"))
        steps.add("strip", PageEdit(removed = content("1"), added = content("2", page = "B")))
        assertEquals(listOf("-2+1", "-1", null), List(3) { undo() })
        assertEquals(listOf("+1", "-1+2", null), List(3) { redo() })
        undo()
        steps.add("strip", drawn("3"))
        assertNull("a new edit ends the redoing", redo())
    }

    @Test
    fun `strokes drawn one right after the other are one step, but not over an edit in between`() {
        steps.addStroke("strip", drawn("1"), nowMs = 0)
        steps.addStroke("strip", drawn("2", page = "B"), nowMs = 100)
        steps.addStroke("strip", drawn("3"), nowMs = 240)
        steps.addStroke("strip", drawn("4"), nowMs = 1000)
        steps.add("strip", PageEdit(removed = content("1")))
        steps.addStroke("strip", drawn("5"), nowMs = 1010)
        assertEquals(listOf("-5", "+1", "-4", "-1-2-3", null), List(5) { undo() })
    }

    /** A newer version of the page was downloaded, without the stroke. */
    @Test
    fun `a step whose content is gone is passed over`() {
        steps.add("strip", drawn("1"))
        steps.add("strip", drawn("2"))
        gone += "2"
        assertEquals(listOf("-1", null), List(2) { undo() })
        assertEquals(listOf("+1", null), List(2) { redo() })
    }

    /** Undoing the first move here would bring the ink back where it began, though it is on the last page still. */
    @Test
    fun `a step with ink on a page that is gone is over, and those before it`() {
        for ([id, from, to] in listOf(Triple(1, "A", "B"), Triple(2, "B", "C"), Triple(3, "C", "D")))
            steps.add("strip", PageEdit(removed = content("$id", page = from), added = content("${id + 1}", page = to)))
        steps.add("strip", drawn("5"))
        pages -= "C"
        assertEquals(listOf("-5", null, null), List(3) { undo() })
        assertEquals(listOf("+5", null), List(2) { redo() })
    }
}
