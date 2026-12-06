package com.ethran.notable.editor.canvas.rectify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Writing must not rectify, a hand-drawn line must. Strokes are given in millimetres and drawn at
 * [PX_PER_MM], with the shipped straightness values: they are what tells the two apart.
 */
class PathStraightnessTest {

    private val thresholds = RectifyThresholds(snapEnabled = false).resolve(PX_PER_MM)
    private val clock = FakeClock()
    private val renderer = FakeRectifyRenderer()
    private val dwells = mutableListOf<Boolean>()

    private val rectifier = PenStrokeRectifier(
        now = { clock.now },
        renderer = renderer,
        thresholds = thresholds,
        surfaceSize = { SCREEN_W to SCREEN_H },
        onDwell = { _, straight -> dwells.add(straight) },
    )

    /** A pen path sampled at [n] + 1 points, over t in 0..1. */
    private fun stroke(n: Int = 200, at: (Float) -> Pair<Float, Float>) =
        (0..n).map { at(it / n.toFloat()) }

    private fun penAt(mm: Pair<Float, Float>) =
        Point2D(200f + mm.first * PX_PER_MM, 300f + mm.second * PX_PER_MM)

    private fun draw(points: List<Pair<Float, Float>>, stepMs: Long = 5) {
        points.forEach {
            clock.advance(stepMs)
            rectifier.move(penAt(it))
        }
    }

    private fun holdAt(point: Pair<Float, Float>, jitterMm: Float = 0f) {
        repeat(80) {
            clock.advance(10)
            rectifier.move(penAt(point.first + jitterMm * (it % 2) to point.second))
        }
    }

    /** Draws [points] and holds the pen at the end; true if that rectified. */
    private fun rectifies(points: List<Pair<Float, Float>>): Boolean {
        val down = penAt(points.first())
        rectifier.penDown(down.x, down.y)
        draw(points)
        holdAt(points.last())
        assertTrue("the hold must have reached the check", dwells.isNotEmpty())
        return rectifier.isActive
    }

    private fun sine(periods: Float, t: Float) = sin(2f * PI.toFloat() * periods * t)

    // --- Lines --------------------------------------------------------------

    @Test
    fun `a straight line rectifies`() {
        assertTrue(rectifies(stroke { t -> 50f * t to 20f * t }))
    }

    @Test
    fun `a line with a hand's bow and wobble rectifies`() {
        assertTrue(rectifies(stroke { t ->
            60f * t to 2f * sin(PI.toFloat() * t) + 0.3f * sine(4f, t)
        }))
    }

    @Test
    fun `a short wobbly dash rectifies`() {
        assertTrue(rectifies(stroke { t -> 5f * t to 0.4f * sin(PI.toFloat() * t) }))
    }

    @Test
    fun `jitter while the pen rests does not make a line crooked`() {
        val down = penAt(0f to 0f)
        rectifier.penDown(down.x, down.y)
        draw(stroke { t -> 5f * t to 0f })
        holdAt(5f to 0f, jitterMm = 0.3f)
        assertTrue(rectifier.isActive)
    }

    // --- Writing ------------------------------------------------------------

    @Test
    fun `a cursive word stays freehand`() {
        // Within the deviation a 40 mm line is allowed; its length gives it away.
        assertFalse(rectifies(stroke(n = 800) { t -> 40f * t to 1.25f * sine(12f, t) }))
    }

    @Test
    fun `an arc stays freehand`() {
        // Barely longer than its chord; its bow gives it away.
        assertFalse(rectifies(stroke { t -> 20f * t to 3f * sin(PI.toFloat() * t) }))
    }

    @Test
    fun `a letter c stays freehand`() {
        assertFalse(rectifies(stroke { t ->
            val angle = -PI.toFloat() / 2f - PI.toFloat() * t
            1.5f * cos(angle) to 1.5f * sin(angle)
        }))
    }

    @Test
    fun `a small s stays freehand`() {
        assertFalse(rectifies(stroke { t -> 0.8f * sine(1f, t) to 3f * t }))
    }

    @Test
    fun `a v tick stays freehand`() {
        assertFalse(rectifies(stroke { t -> 5f * t to if (t < 0.4f) 7.5f * t else 3f - 8f * (t - 0.4f) }))
    }

    @Test
    fun `a stroke scratched back and forth stays freehand`() {
        // Never leaves its line.
        assertFalse(rectifies(stroke { t -> (if (t < 0.5f) 60f * t else 30f - 40f * (t - 0.5f)) to 0f }))
    }

    @Test
    fun `small letters written inside the dwell threshold stay freehand`() {
        val down = penAt(0f to 0f)
        rectifier.penDown(down.x, down.y)
        draw(stroke(n = 50) { t -> 4f * t to 0f })
        // Never resting, yet never further than the threshold from where the loops began.
        draw(stroke { t -> 4f + 0.6f * sine(4f, t) to 0.6f * cos(8f * PI.toFloat() * t) }, stepMs = 10)
        assertTrue("the loops must have read as a dwell", dwells.isNotEmpty())
        assertFalse(rectifier.isActive)
    }

    // --- What a rejected dwell leaves behind --------------------------------

    @Test
    fun `a rejected dwell touches nothing and commits nothing`() {
        rectifies(stroke { t -> 20f * t to 3f * sin(PI.toFloat() * t) })
        assertEquals("freehand must not push anything", emptyList<Any>(), renderer.calls)
        assertNull(rectifier.penUp(400f, 300f))
    }

    @Test
    fun `a hook that pauses can still become a long line`() {
        val down = penAt(0f to 0f)
        rectifier.penDown(down.x, down.y)
        draw(stroke(n = 40) { t -> 2f * t to 1.5f * sin(PI.toFloat() * t) })
        holdAt(2f to 0f)
        assertFalse("the hook alone is not a line", rectifier.isActive)
        assertEquals(listOf(false), dwells)

        draw(stroke { t -> 2f + 58f * t to 0f })
        holdAt(60f to 0f)
        assertTrue("the hook is small against the whole line", rectifier.isActive)
        assertNotNull(rectifier.penUp(800f, 300f))
    }

    @Test
    fun `a crooked stroke does not count against the next`() {
        rectifies(stroke { t -> 20f * t to 3f * sin(PI.toFloat() * t) })
        rectifier.penUp(400f, 300f)
        assertTrue(rectifies(stroke { t -> 20f * t to 0f }))
    }

    @Test
    fun `a line already rectified follows the pen anywhere`() {
        assertTrue(rectifies(stroke { t -> 20f * t to 0f }))
        draw(stroke { t -> 20f * cos(t) to 20f * sin(t) })
        assertTrue("the far end may swing freely", rectifier.isActive)
    }

    private companion object {
        /** About a 10.3" panel's. */
        const val PX_PER_MM = 8.9f
    }
}
