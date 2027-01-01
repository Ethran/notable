package com.ethran.notable.data

import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.toStrokePoints
import com.ethran.notable.editor.utils.Pen
import org.junit.Assert.assertEquals
import org.junit.Test

class PageContentTest {
    private fun stroke(id: String, top: Float = 0f) = Stroke(
        id = id, size = 1f, pen = Pen.BALLPEN, top = top, bottom = top + 1, left = 0f, right = 1f,
        points = emptyList<StrokePoint>().toStrokePoints(), pageId = "page",
    )

    private fun applyEdit(items: List<Stroke>, removed: List<Stroke> = emptyList(), added: List<Stroke> = emptyList()) =
        items.applyEdit(removed, added, complete = true, Stroke::id)

    private val page = listOf(stroke("1"), stroke("2"), stroke("3"))

    @Test
    fun `a moved stroke keeps its place among the others, and its edit gives back where it was`() {
        val moved = stroke("2", top = 50f)
        val after = applyEdit(page, removed = listOf(page[1]), added = listOf(moved))
        assertEquals(listOf(page[0], moved, page[2]), after.items)
        assertEquals(page, applyEdit(after.items, removed = after.added, added = after.removed).items)
    }

    @Test
    fun `what an edit gives back is what the page had, not what the edit named`() {
        val movedMeanwhile = stroke("1", top = 9f)
        val after = applyEdit(listOf(movedMeanwhile), removed = listOf(page[0], page[1]))
        assertEquals(listOf(movedMeanwhile), after.removed)
        assertEquals(emptyList<Stroke>(), after.items)
    }

    @Test
    fun `moving a stroke erased meanwhile does not bring it back`() {
        val after = applyEdit(page.drop(1), removed = listOf(page[0]), added = listOf(stroke("1", top = 50f)))
        assertEquals(page.drop(1), after.items)
        assertEquals(emptyList<Stroke>(), after.added)
    }
}
