package com.ethran.notable.editor.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectBelowGestureTest {
    private var time = 0L
    private val gesture = SelectBelowGesture({ time }, restRadiusPx = 5f, minTravelPx = 50f, holdMs = 600)

    @Test
    fun holdAfterTravelTriggers() {
        gesture.onPenDown(0f, 0f)
        time = 100; gesture.onMove(100f, 0f)
        time = 400; gesture.onMove(102f, 1f)
        assertEquals(300, gesture.untilHold())
        time = 699; assertFalse(gesture.trigger())
        time = 700; assertTrue(gesture.trigger())
        assertTrue(gesture.triggered)
    }

    @Test
    fun movingOnRestartsTheHold() {
        gesture.onPenDown(0f, 0f)
        time = 100; gesture.onMove(100f, 0f)
        time = 600; gesture.onMove(150f, 0f)
        assertEquals(600, gesture.untilHold())
        time = 1000; assertFalse(gesture.trigger())
        time = 1200; assertTrue(gesture.trigger())
    }

    @Test
    fun holdNearTheStartDoesNot() {
        gesture.onPenDown(0f, 0f)
        time = 100; gesture.onMove(20f, 0f)
        time = 2000; assertFalse(gesture.trigger())
    }

    @Test
    fun penDownStartsOver() {
        gesture.onPenDown(0f, 0f)
        time = 100; gesture.onMove(100f, 0f)
        time = 700; assertTrue(gesture.trigger())
        gesture.onPenDown(100f, 0f)
        assertFalse(gesture.triggered)
        assertEquals(listOf(100f), gesture.path().map { it.x })
        time = 2000; assertFalse(gesture.trigger())
    }

    @Test
    fun longStrokeKeepsEveryPoint() {
        gesture.onPenDown(0f, 0f)
        repeat(1999) { gesture.onMove(it + 1f, 0f) }
        val path = gesture.path()
        assertEquals(2000, path.size)
        assertEquals(1999f, path.last().x)
    }
}
