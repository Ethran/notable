package com.ethran.notable.data

import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.toStrokePoints
import com.ethran.notable.editor.utils.Pen
import org.junit.Assert.assertEquals
import org.junit.Test

class PageChangesTest {
    private fun stroke() = Stroke(
        size = 1f, pen = Pen.BALLPEN, top = 0f, bottom = 1f, left = 0f, right = 1f,
        points = emptyList<StrokePoint>().toStrokePoints(), pageId = "page",
    )

    /** They are saved in this order, and come back from the database in the order they were saved. */
    @Test
    fun `strokes stay in the order they were drawn, also after a save that failed`() {
        val drawn = List(50) { stroke() }
        val failed = PageChanges().apply { drawn.take(25).forEach { strokes[it.id] = it } }
        val newer = PageChanges().apply { drawn.drop(25).forEach { strokes[it.id] = it } }
        assertEquals(drawn, failed.apply { putAll(newer) }.strokes.values.toList())
    }
}
