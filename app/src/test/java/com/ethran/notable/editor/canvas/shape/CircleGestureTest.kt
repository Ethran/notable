package com.ethran.notable.editor.canvas.shape

import androidx.compose.ui.geometry.Offset
import com.ethran.notable.editor.canvas.rectify.Point2D
import com.ethran.notable.editor.canvas.rectify.RectBounds
import com.ethran.notable.editor.utils.Pen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class CircleGestureTest {

    private var clock = 1_000L
    private var begun = 0
    private val shown = mutableListOf<Pair<Circle, RectBounds>>()

    // One pixel per millimetre, so the defaults read as pixels.
    private val thresholds = CircleThresholds().resolve(pxPerMm = 1f)

    private val gesture = CircleGesture(
        now = { clock },
        renderer = object : CircleRenderer {
            override fun begin() {
                begun++
            }

            override fun draw(circle: Circle, dirty: RectBounds) {
                shown += circle to dirty
            }
        },
        thresholds = thresholds,
    )

    private fun down(x: Float = 100f, y: Float = 100f, pen: Pen = Pen.BALLPEN, pressure: Float = 0f) =
        gesture.onPenDown(Point2D(x, y, pressure), "page-a", pen, 6f, 3f, 0xFF000000.toInt())

    /** A move late enough after the last push to be shown. */
    private fun move(x: Float, y: Float = 100f) {
        clock += thresholds.minIntervalMs
        gesture.onMove(Point2D(x, y))
    }

    private fun RectBounds.covers(x: Float, y: Float) = x >= left && x <= right && y >= top && y <= bottom

    @Test
    fun penDownStartsTheOverlayAndShowsTheCentre() {
        down()
        assertEquals(1, begun)
        assertEquals(0f, shown.single().first.radiusPx)
        assertTrue(shown.single().second.covers(100f, 100f))
        assertTrue(gesture.isActive)
    }

    @Test
    fun theRadiusFollowsThePenBothWays() {
        down()
        move(150f)
        move(200f, 100f)
        move(130f)
        assertEquals(listOf(0f, 50f, 100f, 30f), shown.map { it.first.radiusPx })
        assertTrue(shown.all { it.first.center == shown[0].first.center })
    }

    @Test
    fun theRadiusIsTheDistanceInAnyDirection() {
        down()
        move(70f, 60f)
        assertEquals(50f, shown.last().first.radiusPx, 0.001f)
    }

    @Test
    fun aShrinkingCircleIsPushedOverTheOneShownBefore() {
        down()
        move(200f)
        move(120f)
        val dirty = shown.last().second
        assertTrue("the old outline is wiped", dirty.covers(200f, 100f) && dirty.covers(100f, 0f))
    }

    @Test
    fun aSmallCircleAfterALargeOneIsNotPushedOverTheLargeOnesArea() {
        down()
        move(400f)
        gesture.onPenUp()
        down()
        assertFalse(shown.last().second.covers(400f, 100f))
    }

    @Test
    fun movesAreThrottledByTimeAndByChange() {
        down()
        clock += thresholds.minIntervalMs - 1
        gesture.onMove(Point2D(200f, 100f))
        assertEquals("too soon", 1, shown.size)
        clock += 1
        gesture.onMove(Point2D(200f, 100f))
        assertEquals(2, shown.size)
        repeat(20) { move(200.5f) }
        assertEquals("a resting pen pushes nothing", 2, shown.size)
    }

    @Test
    fun penUpCommitsTheLastRadiusEvenIfItWasNotShown() {
        down()
        gesture.onMove(Point2D(180f, 100f)) // throttled
        val commit = gesture.onPenUp()!!
        assertEquals(80f, commit.circle!!.radiusPx)
        assertEquals("page-a", commit.pageId)
        assertFalse(gesture.isActive)
        assertNull("only once", gesture.onPenUp())
    }

    @Test
    fun theCommittedAreaCoversTheFurthestThePenWent() {
        down()
        gesture.onMove(Point2D(300f, 100f)) // throttled: firmware ink may be there
        move(120f)
        assertTrue(gesture.onPenUp()!!.dirty.covers(300f, 100f))
    }

    @Test
    fun aTapDrawsNoCircleButItsMarkIsWiped() {
        down()
        gesture.onMove(Point2D(100.5f, 100f))
        val commit = gesture.onPenUp()!!
        assertNull(commit.circle)
        assertTrue(commit.dirty.covers(100f + thresholds.centerMarkPx, 100f))
    }

    @Test
    fun withoutAPositionNothingStarts() {
        gesture.onPenDown(null, "page-a", Pen.BALLPEN, 6f, 3f, 0)
        gesture.onMove(Point2D(200f, 100f))
        assertNull(gesture.onPenUp())
        assertEquals(0, begun)
        assertTrue(shown.isEmpty())
    }

    @Test
    fun anAbandonedGestureReportsItsAreaAndCommitsNothing() {
        down()
        move(200f)
        assertNotNull(gesture.abandon())
        assertNull(gesture.onPenUp())
        assertNull(gesture.abandon())
    }

    @Test
    fun onlyEvenWidthPensAreDrawnAsAPlainCircle() {
        Pen.entries.forEach { pen ->
            val flat = pen in setOf(
                Pen.BALLPEN, Pen.REDBALLPEN, Pen.GREENBALLPEN, Pen.BLUEBALLPEN, Pen.MARKER
            )
            val spec = circlePaint(pen, 0, 6f, 3f)
            assertEquals("$pen", !flat, spec.stamped)
            assertEquals("$pen", pen == Pen.MARKER, spec.darken)
        }
    }

    @Test
    fun strokePointsAreAClosedCircleInPageCoordinates() {
        // Zoomed out too: the page is larger than the screen then.
        listOf(0.5f, 1f, 2f).forEach { zoom ->
            val circle = Circle(Point2D(100f, 60f), 50f, circlePaint(Pen.BALLPEN, 0, 6f, 3f))
            val points = circleStrokePoints(circle, Offset(10f, 20f), zoom)
            assertEquals(points.first(), points.last())
            points.forEach {
                val r = hypot(it.x - (100f / zoom + 10f), it.y - (60f / zoom + 20f))
                assertEquals("zoom $zoom", 50f / zoom, r, 0.01f)
            }
            assertEquals("one pressure", 1, points.map { it.pressure }.distinct().size)
        }
    }

    @Test
    fun aLargeCircleHasMorePointsThanASmallOneWithinLimits() {
        fun count(radius: Float) = circleStrokePoints(
            Circle(Point2D(0f, 0f), radius, circlePaint(Pen.PENCIL, 0, 6f, 3f)), Offset.Zero, 1f
        ).size
        assertEquals(73, count(2f))
        assertTrue(count(300f) > count(100f))
        assertEquals(1201, count(100_000f))
    }
}
