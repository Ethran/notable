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
    private val gone = mutableSetOf<String>()

    private fun content(vararg ids: String) = PageContent(ids.map {
        Stroke(
            id = it, size = 1f, pen = Pen.BALLPEN, top = 0f, bottom = 1f, left = 0f, right = 1f,
            points = noPoints, pageId = "A",
        )
    })

    private fun drawn(vararg ids: String) = PageEdit(added = content(*ids))

    // Makes every edit as asked for, but for the strokes that are gone. What went and what came, by id.
    private fun applyEdit(edit: PageEdit) = PageEdit(PageContent(edit.removed.strokes.filterNot { it.id in gone }), edit.added)
    private fun undo() = steps.undo("A", ::applyEdit).describe()
    private fun redo() = steps.redo("A", ::applyEdit).describe()
    private fun PageEdit?.describe() = this?.run {
        removed.strokes.joinToString("") { "-${it.id}" } + added.strokes.joinToString("") { "+${it.id}" }
    }

    @Test
    fun `steps are undone last first and redone in the order they were made`() {
        steps.add("A", drawn("1"))
        steps.add("A", PageEdit(removed = content("1"), added = content("2")))
        assertEquals(listOf("-2+1", "-1", null), List(3) { undo() })
        assertEquals(listOf("+1", "-1+2", null), List(3) { redo() })
        undo()
        steps.add("A", drawn("3"))
        assertNull("a new edit ends the redoing", redo())
    }

    @Test
    fun `strokes drawn one right after the other are one step, but not over an edit in between`() {
        steps.addStroke("A", drawn("1"), nowMs = 0)
        steps.addStroke("A", drawn("2"), nowMs = 100)
        steps.addStroke("A", drawn("3"), nowMs = 240)
        steps.addStroke("A", drawn("4"), nowMs = 1000)
        steps.add("A", PageEdit(removed = content("1")))
        steps.addStroke("A", drawn("5"), nowMs = 1010)
        assertEquals(listOf("-5", "+1", "-4", "-1-2-3", null), List(5) { undo() })
    }

    /** A newer version of the page was downloaded, without the stroke. */
    @Test
    fun `a step whose content is gone is passed over`() {
        steps.add("A", drawn("1"))
        steps.add("A", drawn("2"))
        gone += "2"
        assertEquals(listOf("-1", null), List(2) { undo() })
        assertEquals(listOf("+1", null), List(2) { redo() })
    }
}
