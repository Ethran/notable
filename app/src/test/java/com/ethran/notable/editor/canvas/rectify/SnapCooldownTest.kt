package com.ethran.notable.editor.canvas.rectify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * A guide the user pulls the line off twice stops snapping for a while, so an angle close to it can
 * be drawn. Whole gestures on a fake clock and panel; angles are of the line from the pen-down
 * point, and 49 degrees is in reach of the 45 guide.
 */
class SnapCooldownTest {

    private val clock = FakeClock()
    private val panel = FakeRectifyRenderer()
    private val rectifier = PenStrokeRectifier(
        now = { clock.now },
        renderer = panel,
        thresholds = RectifyThresholds(
            snapEnabled = true,
            snapStepDeg = 45,
            snapToleranceDeg = 5,
            snapStrength = 1f,
            snapEscapesToMute = 2,
            snapCooldownMs = 5_000,
        ).resolve(pxPerMm = 1f),
        surfaceSize = { SCREEN_W to SCREEN_H },
    )

    private val a = Point2D(400f, 100f)

    private fun at(degrees: Float): Point2D {
        val radians = degrees * Math.PI.toFloat() / 180f
        return Point2D(a.x + cos(radians) * 300f, a.y + sin(radians) * 300f)
    }

    private fun angleOf(b: Point2D): Float =
        atan2(b.y - a.y, b.x - a.x) * 180f / Math.PI.toFloat()

    /** Starts a line and rectifies it at 60 degrees, away from every guide. */
    private fun startLine() {
        rectifier.penDown(a.x, a.y)
        clock.advance(10)
        val b = at(60f)
        rectifier.hold(clock, b.x, b.y, heldMs = clock.now + 900)
        assertTrue("the gesture must rectify", rectifier.isActive)
    }

    /** Moves the pen to [degrees], slowly enough to be shown, and checks the line on the panel. */
    private fun aim(degrees: Float, shows: Float, afterMs: Long = 200) {
        clock.advance(afterMs)
        rectifier.move(at(degrees))
        assertEquals("pen at $degrees", shows, angleOf(panel.bands.last().b), 0.1f)
    }

    /** Pulls the line off the 45 guide twice, which mutes it. */
    private fun rejectFortyFive() {
        aim(43f, shows = 45f)
        aim(52f, shows = 52f)
        aim(49f, shows = 45f)
        aim(51f, shows = 51f)
    }

    private fun lift(): Float {
        val commit = rectifier.penUp()
        assertNotNull("the line must commit", commit)
        return angleOf(commit!!.b)
    }

    @Test
    fun `a guide rejected twice lets a near angle be drawn and committed`() {
        startLine()
        rejectFortyFive()
        aim(49f, shows = 49f)
        aim(46f, shows = 46f)
        aim(49f, shows = 49f)
        assertEquals(49f, lift(), 0.1f)
    }

    @Test
    fun `a guide rejected once still snaps`() {
        startLine()
        aim(43f, shows = 45f)
        aim(52f, shows = 52f)
        aim(47f, shows = 45f)
        assertEquals(45f, lift(), 0.1f)
    }

    @Test
    fun `only the rejected guide is muted`() {
        startLine()
        rejectFortyFive()
        aim(88f, shows = 90f)
        aim(2f, shows = 0f)
        aim(47f, shows = 47f)
    }

    @Test
    fun `escapes of different guides do not add up`() {
        startLine()
        aim(43f, shows = 45f)
        aim(88f, shows = 90f)
        aim(60f, shows = 60f)
        aim(47f, shows = 45f)
    }

    @Test
    fun `the guide snaps again when the pen comes back after the cooldown`() {
        startLine()
        rejectFortyFive()
        aim(60f, shows = 60f)
        // Muted at 51 degrees, 200 ms before 60.
        aim(47f, shows = 47f, afterMs = 4_799)
        aim(60f, shows = 60f)
        aim(47f, shows = 45f)
    }

    @Test
    fun `a pen that came back during the cooldown keeps its angle after it`() {
        startLine()
        rejectFortyFive()
        aim(49f, shows = 49f)
        aim(49f, shows = 49f, afterMs = 10_000)
        aim(48f, shows = 48f)
        assertEquals(48f, lift(), 0.1f)
    }

    @Test
    fun `a pen kept near the guide past the cooldown must leave it to snap again`() {
        startLine()
        rejectFortyFive()
        aim(49f, shows = 49f)
        aim(48f, shows = 48f, afterMs = 10_000)
        aim(55f, shows = 55f)
        aim(48f, shows = 45f)
    }

    @Test
    fun `lifting after a long rest commits the line shown`() {
        startLine()
        rejectFortyFive()
        aim(49f, shows = 49f)
        clock.advance(10_000)
        assertEquals(49f, lift(), 0.1f)
    }

    @Test
    fun `a guide snaps again at once when the pen comes back after the cooldown ran out`() {
        // No move in between: the first one after the cooldown is already near the guide.
        startLine()
        rejectFortyFive()
        aim(47f, shows = 45f, afterMs = 5_000)
    }

    @Test
    fun `the next line starts with every guide`() {
        startLine()
        rejectFortyFive()
        lift()

        startLine()
        aim(43f, shows = 45f)
        aim(52f, shows = 52f)
        aim(47f, shows = 45f)
    }

    @Test
    fun `a sweep too quick to be shown on the guide does not reject it`() {
        startLine()
        repeat(3) {
            // A new angle each time, so it is pushed and the throttle's interval starts here.
            val start = 61f + it
            aim(start, shows = start)
            // Inside that interval, so the panel never shows the snap.
            aim(47f, shows = start, afterMs = 1)
            aim(52f, shows = start, afterMs = 1)
        }
        aim(47f, shows = 45f)
    }
}
