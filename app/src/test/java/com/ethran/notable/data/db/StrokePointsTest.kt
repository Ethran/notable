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
    fun `moving, scaling and normalizing keep the other values and the original`() {
        val original = points.toStrokePoints()
        assertEquals(points.map { it.copy(x = it.x + 10f, y = it.y - 1f) }, original.movedBy(10f, -1f))
        assertEquals(
            points.map { it.copy(x = 2f + (it.x - 2f) * 3f, y = 3f + (it.y - 3f) * 3f) },
            original.scaledAbout(2f, 3f, 3f),
        )
        assertEquals(points.map { it.copy(pressure = it.pressure!! / 200f) }, original.withNormalizedPressure(200f))
        assertEquals(points, original)
    }

    @Test
    fun `arrays of different lengths are refused`() {
        fun twoPoints(ys: Int = 2, pressures: Int = 2, tilts: Int = 2, dts: Int = 2) = StrokePoints(
            FloatArray(2), FloatArray(ys), FloatArray(pressures), ByteArray(tilts), ByteArray(2), ShortArray(dts)
        )
        assertEquals(2, twoPoints().size)
        assertThrows(IllegalArgumentException::class.java) { twoPoints(ys = 1) }
        assertThrows(IllegalArgumentException::class.java) { twoPoints(pressures = 1) }
        assertThrows(IllegalArgumentException::class.java) { twoPoints(tilts = 3) }
        assertThrows(IllegalArgumentException::class.java) { twoPoints(dts = 0) }
    }

    @Test
    fun `a value that only some points have is refused`() {
        val bare = StrokePoint(x = 5f, y = 6f)
        assertThrows(IllegalArgumentException::class.java) { (points + bare).toStrokePoints() }
        assertThrows(IllegalArgumentException::class.java) { (listOf(bare) + points).toStrokePoints() }
    }

    @Test
    fun `a missing pressure draws as full pressure but stays missing when stored`() {
        val missing = listOf(StrokePoint(x = 1f, y = 2f)).toStrokePoints()
        val full = listOf(StrokePoint(x = 1f, y = 2f, pressure = 1f)).toStrokePoints()
        assertEquals(full.pressureOrOne(0), missing.pressureOrOne(0))
        assertEquals(full, decodeStrokePoints(encodeStrokePoints(full)))
        assertEquals(missing, decodeStrokePoints(encodeStrokePoints(missing)))
    }
}
