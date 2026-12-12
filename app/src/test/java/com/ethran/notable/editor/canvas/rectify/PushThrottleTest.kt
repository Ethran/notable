package com.ethran.notable.editor.canvas.rectify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PushThrottleTest {

    private val throttle = PushThrottle(
        moveMm = 10f, intervalMs = 50, fineMoveMm = 2f, fineIntervalMs = 150,
    ).resolve(pxPerMm = 1f)

    @Test
    fun `a real move is pushed at the short interval`() {
        assertFalse(throttle.isDue(movedPx = 10f, elapsedMs = 49))
        assertTrue(throttle.isDue(movedPx = 10f, elapsedMs = 50))
    }

    @Test
    fun `a fine move waits for the long interval`() {
        assertFalse(throttle.isDue(movedPx = 9f, elapsedMs = 149))
        assertTrue(throttle.isDue(movedPx = 9f, elapsedMs = 150))
        assertTrue(throttle.isDue(movedPx = 2f, elapsedMs = 150))
    }

    @Test
    fun `a resting pen is never pushed`() {
        assertFalse(throttle.isDue(movedPx = 1.9f, elapsedMs = 60_000))
    }

    @Test
    fun `distances scale with the panel`() {
        assertEquals(6f, PushThrottle(moveMm = 0.5f).resolve(pxPerMm = 12f).movePx, 0f)
    }

    /** A line pulled slowly: every step the panel shows is a fine one. */
    @Test
    fun `a rectified line follows a slow pen in fine steps`() {
        val clock = FakeClock()
        val renderer = FakeRectifyRenderer()
        val pxPerMm = 12f
        val rectifier = PenStrokeRectifier(
            now = { clock.now },
            renderer = renderer,
            thresholds = RectifyThresholds(snapEnabled = false).resolve(pxPerMm),
            surfaceSize = { SCREEN_W to SCREEN_H },
        )
        rectifier.penDown(100f, 100f)
        clock.advance(10)
        rectifier.move(300f, 200f)
        repeat(100) {
            clock.advance(10)
            rectifier.move(300f, 200f)
        }
        assertTrue(rectifier.isActive)

        // 1 mm a second, for two seconds.
        repeat(200) {
            clock.advance(10)
            rectifier.move(300f + it * 0.01f * pxPerMm, 200f)
        }
        val steps = renderer.bands.map { it.b }.zipWithNext { p, q -> p.distanceTo(q) / pxPerMm }
        assertTrue("steps were $steps mm", steps.isNotEmpty() && steps.max() < 0.2f)
    }
}
