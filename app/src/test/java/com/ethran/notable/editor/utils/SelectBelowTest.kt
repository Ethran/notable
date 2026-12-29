package com.ethran.notable.editor.utils

import com.ethran.notable.data.model.SimplePointF
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectBelowTest {
    // Drawn right to left, from x = 600 to 200, rising to y = 300 between x = 350 and 450.
    private val line = listOf(
        SimplePointF(600f, 500f), SimplePointF(450f, 500f), SimplePointF(450f, 300f),
        SimplePointF(350f, 300f), SimplePointF(350f, 500f), SimplePointF(200f, 500f),
    )
    private val below = Lasso(areaBelow(line, left = 0f, right = 1000f, bottom = 2000f))

    @Test
    fun `below the line, across the page`() {
        assertTrue(below.encloses(400f, 600f))
        assertTrue(below.encloses(10f, 1900f))
        assertTrue(below.encloses(990f, 520f))
    }

    @Test
    fun `under the bump`() {
        assertTrue(below.encloses(400f, 400f))
        assertFalse(below.encloses(300f, 400f))
    }

    @Test
    fun `above the line`() {
        assertFalse(below.encloses(400f, 200f))
        assertFalse(below.encloses(10f, 480f))
        assertFalse(below.encloses(990f, 480f))
    }

    @Test
    fun `concave dip rejects image crossed by the line even when all corners are below`() {
        val dip = listOf(
            SimplePointF(200f, 500f), SimplePointF(350f, 500f), SimplePointF(350f, 700f),
            SimplePointF(450f, 700f), SimplePointF(450f, 500f), SimplePointF(600f, 500f),
        )
        val region = Lasso(areaBelow(dip, left = 0f, right = 1000f, bottom = 2000f))
        assertFalse(region.enclosesRect(300f, 550f, 500f, 650f))
        assertTrue(region.enclosesRect(300f, 750f, 500f, 850f))
    }

    @Test
    fun `vertical line selects the same side regardless of draw direction`() {
        val downward = Lasso(
            areaBelow(listOf(SimplePointF(500f, 200f), SimplePointF(500f, 600f)), 0f, 1000f, 2000f)
        )
        val upward = Lasso(
            areaBelow(listOf(SimplePointF(500f, 600f), SimplePointF(500f, 200f)), 0f, 1000f, 2000f)
        )
        for ((x, y) in listOf(100f to 400f, 900f to 400f, 100f to 100f, 900f to 700f)) {
            assertTrue(downward.encloses(x, y) == upward.encloses(x, y))
        }
    }
}
