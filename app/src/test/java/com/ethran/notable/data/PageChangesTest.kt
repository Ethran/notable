package com.ethran.notable.data

import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.toStrokePoints
import com.ethran.notable.editor.utils.Pen
import org.junit.Assert.assertEquals
import org.junit.Test

class PageChangesTest {
    private fun stroke(id: String, top: Float = 0f) = Stroke(
        id = id, size = 1f, pen = Pen.BALLPEN, top = top, bottom = top + 1, left = 0f, right = 1f,
        points = emptyList<StrokePoint>().toStrokePoints(), pageId = "page",
    )

    private fun changes(vararg changed: Stroke) = PageChanges().apply { changed.forEach { strokes[it.id] = it } }

    /** While red and blue failed to save, red was moved and green drawn. With these ids a HashMap mixes them up. */
    @Test
    fun `strokes reach the saver in the order they were drawn, also after a failed save`() {
        val blue = stroke("blue")
        val movedRed = stroke("red", top = 50f)
        val green = stroke("green")
        val retry = changes(stroke("red"), blue).apply { putAll(changes(movedRed, green)) }
        assertEquals(listOf(movedRed, blue, green), retry.strokes.values.toList())
    }

    @Test
    fun `pages of one edit are saved together, also those joined by a page between them`() {
        fun changes(vararg editedWith: String) = PageChanges().also { it.editedWith += editedWith }
        val changes = mapOf(
            "a" to changes("a", "b"), "x" to changes("x"), "c" to changes("b", "c"),
            "scrolled" to changes(), "b" to changes("a", "b", "c"),
        )
        assertEquals(
            setOf(setOf("a", "b", "c"), setOf("x"), setOf("scrolled")),
            changes.groupedByEdits().map { it.keys }.toSet(),
        )
    }
}
