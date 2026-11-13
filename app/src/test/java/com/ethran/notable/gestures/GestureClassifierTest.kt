package com.ethran.notable.gestures

import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val T0 = 1_000L

class GestureClassifierTest {

    private var clockTime = T0
    private val tracker = PointerTracker(now = { clockTime })

    // Density 1 ⇒ dp values equal px values: tap tolerance 15, two-finger
    // tap tolerance 20, swipe 160, multi-finger swipe 100, smooth-scroll
    // entry 100, swipe noise floor 10.
    private val thresholds = GestureThresholds(Density(1f))
    private val noFlags = GestureFlags(smoothScroll = false)

    private fun classify(
        mode: GestureMode = GestureMode.Normal,
        flags: GestureFlags = noFlags,
    ) = classifyGesture(tracker, mode, flags, thresholds)

    // --- Taps ---------------------------------------------------------------

    @Test
    fun `quick stationary one-finger touch is a tap`() {
        tracker.down(1, 50f, 50f, T0)
        tracker.up(1, 53f, 53f, T0 + 50)
        assertEquals(listOf(GestureEvent.Tap(fingers = 1)), classify())
    }

    @Test
    fun `slow one-finger touch is not a tap`() {
        tracker.down(1, 50f, 50f, T0)
        tracker.up(1, 50f, 50f, T0 + 150)
        assertTrue(classify().isEmpty())
    }

    @Test
    fun `two-finger tap within the timing window`() {
        tracker.down(1, 100f, 100f, T0)
        tracker.down(2, 200f, 100f, T0 + 10)
        tracker.up(1, 100f, 100f, T0 + 75)
        tracker.up(2, 200f, 100f, T0 + 80)
        assertEquals(listOf(GestureEvent.Tap(fingers = 2)), classify())
    }

    @Test
    fun `two-finger touch shorter than the minimum is contact noise, not a tap`() {
        tracker.down(1, 100f, 100f, T0)
        tracker.down(2, 200f, 100f, T0 + 5)
        tracker.up(1, 100f, 100f, T0 + 12)
        tracker.up(2, 200f, 100f, T0 + 15)
        assertTrue(classify().isEmpty())
    }

    @Test
    fun `three-finger tap within the timing window`() {
        tracker.down(1, 100f, 100f, T0)
        tracker.down(2, 200f, 100f, T0 + 10)
        tracker.down(3, 300f, 100f, T0 + 15)
        tracker.up(1, 100f, 100f, T0 + 70)
        tracker.up(2, 200f, 100f, T0 + 72)
        tracker.up(3, 300f, 100f, T0 + 75)
        assertEquals(listOf(GestureEvent.Tap(fingers = 3)), classify())
    }

    @Test
    fun `three-finger touch shorter than the minimum is contact noise, not a tap`() {
        tracker.down(1, 100f, 100f, T0)
        tracker.down(2, 200f, 100f, T0 + 5)
        tracker.down(3, 300f, 100f, T0 + 8)
        tracker.up(1, 100f, 100f, T0 + 10)
        tracker.up(2, 200f, 100f, T0 + 12)
        tracker.up(3, 300f, 100f, T0 + 15)
        assertTrue(classify().isEmpty())
    }

    /**
     * QuickNav owns the three-finger swipe-up, so the same finger count must
     * never read as a tap once the fingers travel. The tap tolerance is what
     * separates the two gestures, so keep it pinned.
     */
    @Test
    fun `three-finger touch with travel is left to QuickNav, not a tap`() {
        tracker.down(1, 100f, 300f, T0)
        tracker.down(2, 200f, 300f, T0 + 10)
        tracker.down(3, 300f, 300f, T0 + 15)
        tracker.moveTo(1, 100f, 260f, T0 + 40)
        tracker.moveTo(2, 200f, 260f, T0 + 45)
        tracker.moveTo(3, 300f, 260f, T0 + 50)
        tracker.up(1, 100f, 260f, T0 + 70)
        tracker.up(2, 200f, 260f, T0 + 72)
        tracker.up(3, 300f, 260f, T0 + 75)
        assertTrue(classify().none { it is GestureEvent.Tap && it.fingers == 3 })
    }

    /**
     * A modal gesture must never be re-read as a tap: `isTwoFingerTap` already
     * refuses to run outside [GestureMode.Normal], and a three-finger tap maps
     * to Redo by default, so a stray classification inside a pan/pinch would
     * put a deleted stroke back on the page.
     */
    @Test
    fun `three-finger tap is not recognized outside normal mode`() {
        tracker.down(1, 100f, 100f, T0)
        tracker.down(2, 200f, 100f, T0 + 10)
        tracker.down(3, 300f, 100f, T0 + 15)
        tracker.up(1, 100f, 100f, T0 + 70)
        tracker.up(2, 200f, 100f, T0 + 72)
        tracker.up(3, 300f, 100f, T0 + 75)

        // Exactly the input that classifies as a tap when mode is Normal.
        assertFalse(isThreeFingerTap(tracker, GestureMode.Transform, thresholds))
        assertFalse(isThreeFingerTap(tracker, GestureMode.Scroll, thresholds))
        assertFalse(isThreeFingerTap(tracker, GestureMode.Selection, thresholds))
        assertTrue(classify(GestureMode.Transform).none { it is GestureEvent.Tap })
        assertEquals(listOf(GestureEvent.Tap(fingers = 3)), classify(GestureMode.Normal))
    }

    // --- Hold (tap-vs-hold timing edges) --------------------------------------

    @Test
    fun `hold triggers at the threshold, not before`() {
        tracker.down(1, 50f, 50f, T0)
        clockTime = T0 + HOLD_THRESHOLD_MS - 1
        assertFalse(isHoldingOneFinger(tracker, GestureMode.Normal, thresholds))
        clockTime = T0 + HOLD_THRESHOLD_MS.toLong()
        assertTrue(isHoldingOneFinger(tracker, GestureMode.Normal, thresholds))
    }

    @Test
    fun `movement beyond the tap tolerance defeats hold`() {
        tracker.down(1, 50f, 50f, T0)
        tracker.moveTo(1, 70f, 50f, T0 + 100) // 20 px > 15 px tolerance
        clockTime = T0 + 400
        assertFalse(isHoldingOneFinger(tracker, GestureMode.Normal, thresholds))
    }

    /** Boox log: a scroll down and back up passed its start after 1 s and became a selection. */
    @Test
    fun `a scroll that comes back past its start is not a hold`() {
        tracker.down(1, 50f, 500f, T0)
        tracker.moveTo(1, 50f, 1400f, T0 + 500) // scrolled
        assertTrue(shouldEnterScroll(tracker, GestureMode.Normal, thresholds))
        tracker.moveTo(1, 50f, 505f, T0 + 1000) // back near where it landed
        clockTime = T0 + 1000
        assertTrue("held, as measured", isHoldingOneFinger(tracker, GestureMode.Normal, thresholds))
        assertFalse(isHoldingOneFinger(tracker, GestureMode.Scroll, thresholds))
    }

    @Test
    fun `a second finger defeats hold`() {
        tracker.down(1, 50f, 50f, T0)
        tracker.down(2, 60f, 50f, T0 + 50)
        clockTime = T0 + 400
        assertFalse(isHoldingOneFinger(tracker, GestureMode.Normal, thresholds))
    }

    // --- QuickNav swipe-up (3+ fingers, app-level) ----------------------------

    @Test
    fun `three fingers swiping up is a quicknav swipe`() {
        tracker.down(1, 100f, 500f, T0)
        tracker.down(2, 200f, 500f, T0 + 10)
        tracker.down(3, 300f, 500f, T0 + 20)
        // All three slide up by 150 px (> 100 px multi-finger threshold).
        tracker.moveTo(1, 100f, 350f, T0 + 120)
        tracker.moveTo(2, 200f, 350f, T0 + 120)
        tracker.moveTo(3, 300f, 350f, T0 + 120)
        assertTrue(isQuickNavSwipe(tracker, thresholds))
    }

    @Test
    fun `a horizontal three-finger swipe is not a quicknav swipe`() {
        tracker.down(1, 100f, 300f, T0)
        tracker.down(2, 200f, 300f, T0 + 10)
        tracker.down(3, 300f, 300f, T0 + 20)
        tracker.moveTo(1, 250f, 290f, T0 + 120)
        tracker.moveTo(2, 350f, 290f, T0 + 120)
        tracker.moveTo(3, 450f, 290f, T0 + 120)
        assertFalse(isQuickNavSwipe(tracker, thresholds))
    }

    @Test
    fun `a short upward travel is not a quicknav swipe`() {
        tracker.down(1, 100f, 500f, T0)
        tracker.down(2, 200f, 500f, T0 + 10)
        tracker.down(3, 300f, 500f, T0 + 20)
        // 60 px up < the 100 px multi-finger threshold.
        tracker.moveTo(1, 100f, 440f, T0 + 120)
        tracker.moveTo(2, 200f, 440f, T0 + 120)
        tracker.moveTo(3, 300f, 440f, T0 + 120)
        assertFalse(isQuickNavSwipe(tracker, thresholds))
    }

    @Test
    fun `two fingers swiping up are not a quicknav swipe`() {
        tracker.down(1, 100f, 500f, T0)
        tracker.down(2, 200f, 500f, T0 + 10)
        tracker.moveTo(1, 100f, 300f, T0 + 120)
        tracker.moveTo(2, 200f, 300f, T0 + 120)
        assertFalse(isQuickNavSwipe(tracker, thresholds))
    }

    // --- Swipes ---------------------------------------------------------------

    @Test
    fun `one-finger horizontal movement past the threshold is a swipe`() {
        tracker.down(1, 100f, 100f, T0)
        tracker.moveTo(1, 350f, 110f, T0 + 150)
        tracker.up(1, 350f, 110f, T0 + 180)
        assertEquals(
            listOf(GestureEvent.Swipe(fingers = 1, direction = GestureEvent.Direction.Right)),
            classify()
        )
    }

    @Test
    fun `leftward movement is a left swipe`() {
        tracker.down(1, 400f, 100f, T0)
        tracker.up(1, 150f, 100f, T0 + 180)
        assertEquals(
            listOf(GestureEvent.Swipe(fingers = 1, direction = GestureEvent.Direction.Left)),
            classify()
        )
    }

    @Test
    fun `three-finger swipe reports three fingers, not two`() {
        tracker.down(1, 100f, 100f, T0)
        tracker.down(2, 100f, 200f, T0 + 10)
        tracker.down(3, 100f, 300f, T0 + 15)
        tracker.moveTo(1, 320f, 100f, T0 + 150)
        tracker.moveTo(2, 330f, 200f, T0 + 150)
        tracker.moveTo(3, 340f, 300f, T0 + 150)
        tracker.up(1, 320f, 100f, T0 + 180)
        tracker.up(2, 330f, 200f, T0 + 182)
        tracker.up(3, 340f, 300f, T0 + 185)
        assertEquals(
            listOf(GestureEvent.Swipe(fingers = 3, direction = GestureEvent.Direction.Right)),
            classify()
        )
    }

    @Test
    fun `no swipe outside Normal mode`() {
        tracker.down(1, 100f, 100f, T0)
        tracker.moveTo(1, 400f, 100f, T0 + 150)
        assertTrue(classify(mode = GestureMode.Transform).isEmpty())
    }

    // --- Discrete scroll --------------------------------------------------------

    @Test
    fun `vertical movement past the threshold is a discrete scroll`() {
        tracker.down(1, 100f, 100f, T0)
        tracker.moveTo(1, 105f, 350f, T0 + 150)
        tracker.up(1, 105f, 350f, T0 + 180)
        assertEquals(listOf(GestureEvent.VerticalScroll(250f)), classify())
    }

    @Test
    fun `smooth scroll setting suppresses the discrete scroll event`() {
        tracker.down(1, 100f, 100f, T0)
        tracker.up(1, 105f, 350f, T0 + 180)
        val flags = GestureFlags(smoothScroll = true)
        assertTrue(classify(flags = flags).isEmpty())
    }

    // --- Pinch is not a tap ---------------------------------------------------------

    /** 60 to 70 px in 100 ms: under the two-finger tap's travel and time, over the pinch threshold. */
    @Test
    fun `a short quick pinch is not a two-finger tap`() {
        tracker.down(1, 0f, 0f, T0)
        tracker.down(2, 60f, 0f, T0 + 10)
        tracker.moveTo(2, 70f, 0f, T0 + 80)
        tracker.up(2, 70f, 0f, T0 + 100)
        tracker.up(1, 0f, 0f, T0 + 102)
        assertTrue(classify().isEmpty())
    }

    // --- Drag or pinch ------------------------------------------------------------

    /** Fingers 300 px apart drag 600 px down and drift 60 px apart: a drag. */
    @Test
    fun `a long two-finger drag whose fingers drift apart does not pinch`() {
        tracker.down(1, 100f, 100f, T0)
        tracker.down(2, 400f, 100f, T0 + 10)
        tracker.moveTo(1, 70f, 700f, T0 + 300)
        tracker.moveTo(2, 430f, 700f, T0 + 300)
        assertFalse(isPinching(tracker, thresholds))
    }

    /** As the receiver drives it: each stretch of dragging by the slop restarts the measure. */
    @Test
    fun `a pinch after a long two-finger drag pinches`() {
        tracker.down(1, 100f, 100f, T0)
        tracker.down(2, 400f, 100f, T0 + 10)
        for (step in 1..20) {
            val y = 100f + step * 20f // 400 px down, drifting 1 px apart per step
            tracker.moveTo(1, 100f - step * 0.5f, y, T0 + 10 + step * 30L)
            tracker.moveTo(2, 400f + step * 0.5f, y, T0 + 10 + step * 30L)
            assertFalse("step $step drags", isPinching(tracker, thresholds))
            if (tracker.liveCenterTravel() > thresholds.pinchSlopPx) tracker.restartSpreadMeasure()
        }
        // Then the fingers spread 80 px, staying where they are.
        tracker.moveTo(1, 50f, 500f, T0 + 700)
        tracker.moveTo(2, 450f, 500f, T0 + 700)
        assertTrue(isPinching(tracker, thresholds))
    }

    @Test
    fun `fingers spreading apart pinch, also with one of them still`() {
        tracker.down(1, 100f, 100f, T0)
        tracker.down(2, 300f, 100f, T0 + 10)
        tracker.moveTo(1, 80f, 100f, T0 + 50)
        tracker.moveTo(2, 320f, 100f, T0 + 50)
        assertFalse("40 px apart: within the slop", isPinching(tracker, thresholds))
        tracker.moveTo(1, 50f, 100f, T0 + 100)
        tracker.moveTo(2, 350f, 100f, T0 + 100)
        assertTrue(isPinching(tracker, thresholds))

        val anchored = PointerTracker(now = { T0 })
        anchored.down(1, 100f, 100f, T0)
        anchored.down(2, 300f, 100f, T0 + 10)
        anchored.moveTo(2, 400f, 100f, T0 + 100) // spread 100, center moved 50
        assertTrue(isPinching(anchored, thresholds))
    }

    // --- Mode-entry predicates ------------------------------------------------------

    @Test
    fun `scroll entry needs one finger past the smooth threshold in Normal mode`() {
        tracker.down(1, 100f, 100f, T0)
        tracker.moveTo(1, 102f, 250f, T0 + 80)
        assertTrue(shouldEnterScroll(tracker, GestureMode.Normal, thresholds))
        assertFalse(shouldEnterScroll(tracker, GestureMode.Scroll, thresholds))
    }

    @Test
    fun `transform entry needs two fingers translating together`() {
        tracker.down(1, 100f, 100f, T0)
        tracker.down(2, 200f, 100f, T0 + 20)
        // Two fingers just resting do nothing.
        assertFalse(
            shouldEnterTransform(
                tracker,
                GestureMode.Normal,
                thresholds,
                pinchZoom = false
            )
        )
        // Both fingers slide right by 50 px (> 40 px pan-enter): centroid moves.
        tracker.moveTo(1, 150f, 100f, T0 + 60)
        tracker.moveTo(2, 250f, 100f, T0 + 60)
        assertTrue(
            shouldEnterTransform(
                tracker,
                GestureMode.Normal,
                thresholds,
                pinchZoom = false
            )
        )
        // Not while already in another mode.
        assertFalse(
            shouldEnterTransform(
                tracker,
                GestureMode.Scroll,
                thresholds,
                pinchZoom = false
            )
        )
    }

    @Test
    fun `a pinch enters transform only when pinch zoom is on`() {
        tracker.down(1, 0f, 0f, T0)
        tracker.down(2, 100f, 0f, T0 + 10)
        tracker.moveTo(2, 108f, 0f, T0 + 80) // ratio 0.08 < 0.12, centroid travel 4 < 40
        assertFalse(
            shouldEnterTransform(
                tracker,
                GestureMode.Normal,
                thresholds,
                pinchZoom = true
            )
        )
        tracker.moveTo(2, 115f, 0f, T0 + 90) // ratio 0.15 > 0.12 (still centroid travel 7.5 < 40)
        assertTrue(
            shouldEnterTransform(
                tracker,
                GestureMode.Normal,
                thresholds,
                pinchZoom = true
            )
        )
        // With pinch zoom off, the same pinch does nothing.
        assertFalse(
            shouldEnterTransform(
                tracker,
                GestureMode.Normal,
                thresholds,
                pinchZoom = false
            )
        )
    }
}
