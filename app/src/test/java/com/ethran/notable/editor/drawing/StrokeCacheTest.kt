package com.ethran.notable.editor.drawing

import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.utils.Pen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StrokeCacheTest {
    private val cache = StrokeCache<String>(maxBytes = 100)

    private fun stroke(id: String, page: String = id) = Stroke(
        id = id, pageId = page, size = 1f, pen = Pen.FOUNTAIN,
        top = 0f, bottom = 1f, left = 0f, right = 1f, points = emptyList(),
    )

    @Test
    fun `an edited stroke doesn't get what was made before the edit`() {
        val stroke = stroke("s")
        cache.put(stroke, "before", 60)
        val edited = stroke.copy(size = 2f)
        assertNull(cache[edited])
        cache.put(edited, "after", 60)
        assertEquals("after", cache[edited])
        assertEquals(60L, cache.size)
    }

    @Test
    fun `out of room, only pages not kept go, the one used longest ago first`() {
        val all = listOf("a", "b", "c", "d").map { stroke(it) }
        val (a, b, c, d) = all
        listOf(a, b, c).forEach { cache.put(it, it.id, 30) }
        assertEquals("a", cache[a])   // used after b
        cache.keep(setOf("c", "d"))
        cache.put(d, "d", 30)
        assertEquals(listOf("a", null, "c", "d"), all.map { cache[it] })
        cache.keep(setOf("a", "c", "d"))
        cache.put(b, "b", 30)
        assertEquals(listOf("a", null, "c", "d"), all.map { cache[it] })
    }
}
