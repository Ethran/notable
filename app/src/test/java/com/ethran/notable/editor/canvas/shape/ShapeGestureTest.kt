package com.ethran.notable.editor.canvas.shape

import androidx.compose.ui.geometry.Offset
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.editor.canvas.rectify.Point2D
import com.ethran.notable.editor.canvas.rectify.RectBounds
import com.ethran.notable.editor.state.Shape
import com.ethran.notable.editor.utils.Pen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot

class ShapeGestureTest {

    private class Shown(val shape: DragShape, val outline: Boolean, val dirty: RectBounds)

    private var clock = 1_000L
    private var begun = 0
    private val shown = mutableListOf<Shown>()

    // One pixel per millimetre, so the defaults read as pixels.
    private val thresholds = ShapeThresholds().resolve(pxPerMm = 1f)

    private val gesture = ShapeGesture(
        now = { clock },
        renderer = object : ShapeRenderer {
            override fun begin() {
                begun++
            }

            override fun draw(shape: DragShape, outline: Boolean, dirty: RectBounds) {
                shown += Shown(shape, outline, dirty)
            }
        },
        thresholds = thresholds,
    )

    private fun down(shape: Shape, x: Float = 100f, y: Float = 100f) =
        gesture.onPenDown(shape, Point2D(x, y), "page-a", Pen.BALLPEN, 6f, 3f, 0xFF000000.toInt())

    /** A move late enough after the last push to be shown. */
    private fun move(x: Float, y: Float = 100f) {
        clock += thresholds.push.intervalMs
        gesture.onMove(Point2D(x, y))
    }

    private fun RectBounds.covers(x: Float, y: Float) = x >= left && x <= right && y >= top && y <= bottom

    private fun DragShape.edges() = listOf(left, top, right, bottom)

    private fun shape(shape: Shape, a: Point2D, b: Point2D, pen: Pen = Pen.BALLPEN) =
        DragShape(shape, a, b, shapePaint(pen, 0, 6f, 3f))

    // --- Every shape ---

    @Test
    fun penDownStartsTheOverlayAndShowsOnlyTheMark() {
        Shape.entries.forEach {
            shown.clear()
            begun = 0
            down(it)
            assertEquals(1, begun)
            assertFalse("$it", shown.single().outline)
            assertTrue(shown.single().dirty.covers(100f + thresholds.markPx, 100f))
            assertTrue(gesture.isActive)
            gesture.onPenUp()
        }
    }

    @Test
    fun movesAreThrottledByTimeAndByChange() {
        Shape.entries.forEach {
            shown.clear()
            down(it)
            clock += thresholds.push.intervalMs - 1
            gesture.onMove(Point2D(200f, 160f))
            assertEquals("$it: too soon", 1, shown.size)
            clock += 1
            gesture.onMove(Point2D(200f, 160f))
            assertEquals(2, shown.size)
            repeat(20) { move(200.1f, 160f) }
            assertEquals("$it: a resting pen pushes nothing", 2, shown.size)
            gesture.onPenUp()
        }
    }

    @Test
    fun aFineAdjustmentIsShownToo() {
        Shape.entries.forEach {
            down(it)
            move(200f, 160f)
            shown.clear()
            move(200.4f, 160f)
            assertEquals("$it: too soon for so small a move", 0, shown.size)
            clock += thresholds.push.fineIntervalMs
            gesture.onMove(Point2D(200.4f, 160f))
            assertEquals("$it", Point2D(200.4f, 160f), shown.single().shape.b)
            gesture.onPenUp()
        }
    }

    @Test
    fun penUpCommitsTheLastPositionEvenIfItWasNotShown() {
        Shape.entries.forEach {
            down(it)
            gesture.onMove(Point2D(180f, 160f)) // throttled
            val commit = gesture.onPenUp()!!
            assertEquals(Point2D(180f, 160f), commit.drawn!!.b)
            assertEquals(it, commit.drawn!!.shape)
            assertEquals("page-a", commit.pageId)
            assertFalse(gesture.isActive)
            assertNull("only once", gesture.onPenUp())
        }
    }

    @Test
    fun theCommittedAreaCoversTheFurthestThePenWent() {
        Shape.entries.forEach {
            down(it)
            gesture.onMove(Point2D(300f, 20f)) // throttled: firmware ink may be there
            move(120f, 120f)
            assertTrue("$it", gesture.onPenUp()!!.dirty.covers(300f, 20f))
        }
    }

    @Test
    fun aTapDrawsNothingButItsMarkIsWiped() {
        Shape.entries.forEach {
            down(it)
            gesture.onMove(Point2D(100.4f, 100.4f))
            val commit = gesture.onPenUp()!!
            assertNull("$it", commit.drawn)
            assertTrue(commit.dirty.covers(100f + thresholds.markPx, 100f))
        }
    }

    @Test
    fun withoutAPositionNothingStarts() {
        gesture.onPenDown(Shape.CIRCLE, null, "page-a", Pen.BALLPEN, 6f, 3f, 0)
        gesture.onMove(Point2D(200f, 100f))
        assertNull(gesture.onPenUp())
        assertEquals(0, begun)
        assertTrue(shown.isEmpty())
    }

    @Test
    fun anAbandonedGestureReportsItsAreaAndCommitsNothing() {
        down(Shape.RECTANGLE)
        move(200f, 200f)
        assertNotNull(gesture.abandon())
        assertNull(gesture.onPenUp())
        assertNull(gesture.abandon())
    }

    @Test
    fun aGestureDoesNotPushOverTheOneBefore() {
        down(Shape.CIRCLE)
        move(400f)
        gesture.onPenUp()
        down(Shape.CIRCLE)
        assertFalse(shown.last().dirty.covers(400f, 100f))
    }

    @Test
    fun onlyEvenWidthPensAreDrawnAsAPlainLine() {
        val flat = setOf(Pen.BALLPEN, Pen.REDBALLPEN, Pen.GREENBALLPEN, Pen.BLUEBALLPEN, Pen.MARKER)
        Pen.entries.forEach { pen ->
            val spec = shapePaint(pen, 0, 6f, 3f)
            assertEquals("$pen", pen !in flat, spec.stamped)
            assertEquals("$pen", pen == Pen.MARKER, spec.darken)
        }
    }

    /** `drawBallPenStroke` drops points 30 or more apart vertically; a shape must have none. */
    @Test
    fun outlinesAreClosedAndDenseAtEverySize() {
        Shape.entries.forEach { kind ->
            listOf(0.1f, 1f, 4f).forEach { zoom ->
                listOf(2f, 100f, 1500f).forEach { size ->
                    val points = shapeStrokePoints(
                        shape(kind, Point2D(50f, 60f), Point2D(50f + size, 60f - size)), Offset(10f, 20f), zoom
                    )
                    assertEquals(points.first(), points.last())
                    val gap = points.zipWithNext().maxOf { (p, q) -> hypot(q.x - p.x, q.y - p.y) }
                    assertTrue("$kind, zoom $zoom, size $size: gap $gap", gap < 21f)
                    assertEquals("one pressure", 1, points.map { it.pressure }.distinct().size)
                }
            }
        }
    }

    // --- Circle ---

    @Test
    fun theRadiusFollowsThePenBothWaysInAnyDirection() {
        down(Shape.CIRCLE)
        move(150f)
        move(200f)
        move(70f, 60f)
        assertEquals(listOf(0f, 50f, 100f, 50f), shown.map { it.shape.radiusPx })
        assertEquals(listOf(50f, 50f, 150f, 150f), shown.last().shape.edges())
        assertTrue("the old outline is wiped", shown.last().dirty.covers(200f, 100f))
    }

    @Test
    fun movingAlongTheCirclePushesNothing() {
        down(Shape.CIRCLE)
        move(150f)
        move(100f, 150f)
        move(50f)
        assertEquals(2, shown.size)
    }

    @Test
    fun circlePointsAreOnTheCircleInPageCoordinates() {
        listOf(0.5f, 1f, 2f).forEach { zoom ->
            val circle = shape(Shape.CIRCLE, Point2D(100f, 60f), Point2D(150f, 60f))
            shapeStrokePoints(circle, Offset(10f, 20f), zoom).forEach {
                val r = hypot(it.x - (100f / zoom + 10f), it.y - (60f / zoom + 20f))
                assertEquals("zoom $zoom", 50f / zoom, r, 0.01f)
            }
        }
    }

    // --- Rectangle ---

    @Test
    fun theRectangleGrowsTowardsThePenInEveryDirection() {
        // left, top, right, bottom; the pen goes down at (400, 400).
        val expected = mapOf(
            Point2D(600f, 500f) to listOf(400f, 400f, 600f, 500f), // right, down
            Point2D(600f, 300f) to listOf(400f, 300f, 600f, 400f), // right, up
            Point2D(250f, 500f) to listOf(250f, 400f, 400f, 500f), // left, down
            Point2D(250f, 300f) to listOf(250f, 300f, 400f, 400f), // left, up
        )
        expected.forEach { (pen, edges) ->
            down(Shape.RECTANGLE, 400f, 400f)
            move(pen.x, pen.y)
            assertTrue(shown.last().outline)
            assertEquals(edges, gesture.onPenUp()!!.drawn!!.edges())
        }
    }

    @Test
    fun oneDragCanShrinkAndFlipTheRectangleAroundItsCorner() {
        down(Shape.RECTANGLE, 400f, 400f)
        move(600f, 500f)
        move(450f, 420f)
        move(250f, 420f)
        move(250f, 300f)
        assertEquals(
            listOf(
                listOf(400f, 400f, 600f, 500f),
                listOf(400f, 400f, 450f, 420f),
                listOf(250f, 400f, 400f, 420f),
                listOf(250f, 300f, 400f, 400f),
            ),
            shown.drop(1).map { it.shape.edges() },
        )
        // Each push also covers the rectangle shown before it.
        shown.drop(1).zipWithNext().forEach { (before, after) ->
            assertTrue(after.dirty.covers(before.shape.left, before.shape.top))
            assertTrue(after.dirty.covers(before.shape.right, before.shape.bottom))
        }
    }

    @Test
    fun aFlatRectangleIsNeitherShownNorDrawn() {
        down(Shape.RECTANGLE, 400f, 400f)
        move(600f, 400f)
        assertFalse(shown.last().outline)
        assertNull(gesture.onPenUp()!!.drawn)
    }

    @Test
    fun rectanglePointsRunAlongTheSidesThroughEveryCorner() {
        val points = shapeStrokePoints(
            shape(Shape.RECTANGLE, Point2D(400f, 400f), Point2D(250f, 300f)), Offset(10f, 20f), 2f
        )
        fun has(x: Float, y: Float) = points.any { it.x == x && it.y == y }
        // Page coordinates: screen / 2 + scroll.
        assertTrue(has(210f, 220f) && has(135f, 220f) && has(135f, 170f) && has(210f, 170f))
        fun onASide(p: StrokePoint) =
            listOf(135f, 210f).any { abs(p.x - it) < 0.01f } || listOf(170f, 220f).any { abs(p.y - it) < 0.01f }
        assertTrue(points.all(::onASide))
        assertTrue(points.all { it.x in 135f..210f && it.y in 170f..220f })
    }
}
