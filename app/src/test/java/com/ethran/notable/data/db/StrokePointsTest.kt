package com.ethran.notable.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class StrokePointsTest {

    private val points = listOf(
        StrokePoint(x = 1f, y = 2f, pressure = 100f, tiltX = -10, tiltY = 20, dt = 0.toUShort()),
        StrokePoint(x = 3f, y = 4f, pressure = 200f, tiltX = -5, tiltY = 25, dt = 65535.toUShort()),
    )

    @Test
    fun `moving and normalizing keep the other values`() {
        assertEquals(
            points.map { it.copy(x = it.x + 10f, y = it.y - 1f) },
            points.toStrokePoints().movedBy(10f, -1f)
        )
        assertEquals(
            points.map { it.copy(pressure = it.pressure!! / 200f) },
            points.toStrokePoints().withPressureDividedBy(200f)
        )
    }

    @Test
    fun `a value that only some points have is refused`() {
        val bare = StrokePoint(x = 5f, y = 6f)
        assertThrows(IllegalArgumentException::class.java) { (points + bare).toStrokePoints() }
        assertThrows(IllegalArgumentException::class.java) { (listOf(bare) + points).toStrokePoints() }
    }
}
