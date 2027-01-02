package com.ethran.notable.editor.drawing

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.blue
import androidx.core.graphics.createBitmap
import androidx.core.graphics.green
import androidx.core.graphics.red
import androidx.core.graphics.set
import androidx.core.graphics.withTranslation
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.toStrokePoints
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.drawing.onyx.OnyxStrokeRenderer
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.handleDraw
import com.ethran.notable.editor.utils.handleErase
import com.ethran.notable.editor.utils.offsetStroke
import com.ethran.notable.testing.SheetPageViews
import com.ethran.notable.testing.onMain
import com.ethran.notable.testing.testStroke
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.DomainError
import io.mockk.every
import io.mockk.mockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

private const val POINTS = 60

// Of 255. A recording is moved to its place as a whole, which may shade an edge one step
// differently, and Android 11 knows only 16 steps. A tenth of a pixel off its place, a stroke
// would differ by about 25.
private const val MAX_DIFFERENCE = 16

private val OPAQUE = Color.rgb(40, 90, 200)
private val SEE_THROUGH = Color.argb(128, 40, 90, 200)

/** A stroke drawn from its recording looks as its pen draws it, and the slow pen runs only once. */
@RunWith(AndroidJUnit4::class)
class StrokeRecorderTest {

    private val areaInView = Rect(990, 2000, 1351, 2241)
    private val white = createBitmap(300, 200).apply { eraseColor(Color.WHITE) }

    private fun stroke(pen: Pen = Pen.FOUNTAIN, tilt: Int = 0): Stroke {
        val points = List(POINTS) { i ->
            StrokePoint(
                x = 1000f + 5 * i, y = 2100f + 60 * sin(i / 6f), pressure = 0.2f + 0.6f * abs(sin(i / 11f)),
                tiltX = tilt, tiltY = 0,
            )
        }
        val size = 8f
        return Stroke(
            pageId = "test-page", pen = pen, size = size, maxPressure = 1, points = points.toStrokePoints(),
            top = points.minOf { it.y } - size, bottom = points.maxOf { it.y } + size,
            left = points.minOf { it.x } - size, right = points.maxOf { it.x } + size,
        )
    }

    /** What [draw] draws on a page that is zoomed and scrolled by fractions of a pixel. */
    private fun render(draw: (Canvas, Offset) -> Unit): Bitmap = createBitmap(300, 200).also {
        val canvas = Canvas(it)
        canvas.drawColor(Color.WHITE)
        canvas.scale(0.83f, 0.83f)
        draw(canvas, Offset(-990.4f, -2000.7f))
    }

    private fun StrokeRecorder.render(strokes: List<Stroke>): Bitmap =
        render { canvas, offset -> drawStrokes(canvas, strokes, offset) }

    private fun difference(a: Bitmap, b: Bitmap): Int = differences(a, b).max()

    private fun differingPixels(a: Bitmap, b: Bitmap): Int = differences(a, b).count { it > MAX_DIFFERENCE }

    /** How far each pixel of [a] is from that of [b], in the colour channel that differs most. */
    private fun differences(a: Bitmap, b: Bitmap): IntArray {
        val ours = a.pixels()
        val theirs = b.pixels()
        return IntArray(ours.size) { i ->
            val p = ours[i]
            val q = theirs[i]
            maxOf(abs(p.red - q.red), abs(p.green - q.green), abs(p.blue - q.blue))
        }
    }

    /**
     * How many pixels have ink in only one of the pictures, other than at the edges of [byPen]'s ink. An
     * edge may fall on the next pixel: Android 11 doesn't smooth it.
     */
    private fun wrongPixelsOffTheEdges(byPen: Bitmap, other: Bitmap): Int {
        val pen = byPen.pixels()
        val differences = differences(byPen, other)
        return pen.indices.count { i ->
            differences[i] > 127 &&
                listOf(i - 1, i + 1, i - byPen.width, i + byPen.width).all { pen.getOrNull(it) == pen[i] }
        }
    }

    private fun Bitmap.pixels() = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }

    /** Draws every stroke like a ballpoint or [pen], but fails the first [failures] runs. Counts its runs. */
    private class CountingRenderer(
        private val pen: StrokeRenderer = AppStrokeRenderer,
        private val failures: Int = 0,
        private val onRun: () -> Unit = {},
    ) : StrokeRenderer {
        val runs = AtomicInteger()

        override fun drawStroke(
            canvas: Canvas, stroke: Stroke, offset: Offset
        ): AppResult<Unit, DomainError> {
            val run = runs.incrementAndGet()
            onRun()
            if (run <= failures) return AppResult.Error(DomainError.DrawingError("No pen"))
            return pen.drawStroke(canvas, stroke, offset)
        }

        override fun shapesOf(stroke: Stroke): List<Path>? =
            pen.shapesOf(stroke)?.also {
                runs.incrementAndGet()
                onRun()
            }
    }

    @Test
    fun recordedStroke_looksAsDrawn_alsoAfterAnEdit() = assertLooksAsDrawnBy(AppStrokeRenderer)

    @Test
    fun recordedStroke_looksAsDrawnByTheFountainPen() {
        // The Onyx pens have native code for ARM only, so they don't run on an x86 emulator.
        assumeTrue(Build.SUPPORTED_ABIS.first().startsWith("arm"))
        assertLooksAsDrawnBy(OnyxStrokeRenderer)
    }

    /** Also shows that these pens can run on several threads. */
    @Test
    fun strokesOfEverySlowPen_recordedAtOnce_lookAsDrawn() = runBlocking {
        assumeTrue(Build.SUPPORTED_ABIS.first().startsWith("arm"))
        val slowPens = Pen.entries.filter { StrokeStyleRegistry.forPen(it)?.worthRecording == true }
        for (pen in slowPens) for (color in listOf(OPAQUE, SEE_THROUGH)) {
            val equalStrokes = List(8) { stroke(pen, tilt = 60).copy(color = color) }
            val recorder = StrokeRecorder(OnyxStrokeRenderer)
            recorder.recordAhead(equalStrokes, areaInView)
            val byPen = render { canvas, offset ->
                OnyxStrokeRenderer.drawStroke(canvas, equalStrokes[0], offset)
            }
            val ink = differingPixels(byPen, white)
            assertTrue("$pen draws", ink > 1000)
            // Charcoal strokes drawn at once have some of their grains elsewhere, but the same shading.
            val allowed = if (pen == Pen.CHARCOAL) ink / 4 else ink / 100
            for (state in listOf("recorded", "merged")) {
                if (state == "merged") recorder.recordAndMerge(equalStrokes, areaInView)
                val different = equalStrokes.maxOf { differingPixels(byPen, recorder.render(listOf(it))) }
                assertTrue("$pen $state: $different of $ink pixels differ", different <= allowed)
            }
        }
    }

    @Test
    fun recordedTexture_looksAsStamped() {
        for (color in listOf(OPAQUE, SEE_THROUGH)) {
            val stroke = stroke(Pen.PENCIL, tilt = 60).copy(color = color)
            val byPen = render { canvas, offset -> StampingRenderer.drawStroke(canvas, stroke, offset) }
            assertTrue("the pen draws", difference(byPen, white) > 100)
            val pen = CountingRenderer(StampingRenderer)
            val recorder = StrokeRecorder(pen)
            repeat(2) { assertEquals(0, difference(byPen, recorder.render(listOf(stroke)))) }
            assertEquals("runs of the pen", if (color == OPAQUE) 1 else 2, pen.runs.get())
        }
    }

    private fun ring(color: Int = OPAQUE): Stroke = stroke().let { stroke ->
        stroke.copy(color = color, points = stroke.points.mapIndexed { i, point ->
            val angle = 2 * PI.toFloat() * i / POINTS
            point.copy(x = 1150f + 50 * cos(angle), y = 2100f + 50 * sin(angle))
        }.toStrokePoints())
    }

    /** Wrongly merged, the hole of the ring would be filled in, or a part of its band missing. */
    @Test
    fun mergedShapes_lookAsDrawn() = runBlocking {
        val ring = ring()
        val byPen = render { canvas, offset -> ShapesRenderer.drawStroke(canvas, ring, offset) }
        assertTrue("the pen draws", differingPixels(byPen, white) > 1000)

        val pen = CountingRenderer(ShapesRenderer)
        // Another stroke fits in only once the ring is merged. Otherwise it pushes the ring out.
        val recorder = StrokeRecorder(pen, maxBytes = (1.5 * StrokeRecording.bytesFor(ring)).toInt())
        recorder.recordAndMerge(listOf(ring), areaInView)
        recorder.render(listOf(ring()))
        assertEquals("wrong pixels", 0, wrongPixelsOffTheEdges(byPen, recorder.render(listOf(ring))))
        assertEquals("each stroke once", 2, pen.runs.get())
    }

    /** Merged, it would be lighter where the pen draws twice. */
    @Test
    fun seeThroughShapes_lookAsDrawn() = runBlocking {
        val ring = ring(SEE_THROUGH)
        val byPen = render { canvas, offset -> ShapesRenderer.drawStroke(canvas, ring, offset) }
        val recorder = StrokeRecorder(ShapesRenderer)
        recorder.recordAndMerge(listOf(ring), areaInView)
        assertEquals(0, difference(byPen, recorder.render(listOf(ring))))
    }

    /** As when the page is turned during the merge: back in, it would push out a stroke of the new page. */
    @Test
    fun strokeDroppedWhileItIsMerged_staysDropped() = runBlocking {
        val [left, shown] = List(2) { ring() }
        lateinit var recorder: StrokeRecorder
        var reads = 0
        val pen = CountingRenderer(object : StrokeRenderer by ShapesRenderer {
            // Read once to draw the recording, and once more to merge it.
            override fun shapesOf(stroke: Stroke): List<Path> {
                val shapes = ShapesRenderer.shapesOf(stroke)
                if (stroke.id != left.id) return shapes
                return object : List<Path> by shapes {
                    override fun iterator(): Iterator<Path> {
                        if (++reads == 2) recorder.render(listOf(shown))
                        return shapes.iterator()
                    }
                }
            }
        })
        recorder = StrokeRecorder(pen, maxBytes = StrokeRecording.bytesFor(left).toInt())
        recorder.recordAndMerge(listOf(left), areaInView)
        recorder.render(listOf(shown))
        assertEquals("reads of the shapes", 2, reads)
        assertEquals("each stroke once", 2, pen.runs.get())
    }

    /**
     * Fills a small shape with nine corners around each point. They overlap, like those of the fountain
     * pen, which also draws a stroke in several parts.
     */
    private object ShapesRenderer : StrokeRenderer {
        override fun drawStroke(
            canvas: Canvas, stroke: Stroke, offset: Offset
        ): AppResult<Unit, DomainError> {
            val paint = Paint().apply { color = stroke.color }
            canvas.withTranslation(offset.x, offset.y) { shapesOf(stroke).forEach { drawPath(it, paint) } }
            return AppResult.Success(Unit)
        }

        override fun shapesOf(stroke: Stroke): List<Path> {
            val parts = List(2) { Path() }
            stroke.points.forEachIndexed { i, point ->
                val part = parts[2 * i / POINTS]
                for (corner in 0 until 9) {
                    val angle = 2 * PI.toFloat() * corner / 9 + i
                    val x = point.x + stroke.size * cos(angle)
                    val y = point.y + stroke.size * sin(angle)
                    if (corner == 0) part.moveTo(x, y) else part.lineTo(x, y)
                }
                part.close()
            }
            return parts
        }
    }

    @Test
    fun textureTooLargeForTheMemory_isNotRecorded() {
        val shading = stroke(Pen.PENCIL).copy(right = 1e6f, bottom = 1e6f)
        assertNull(StrokeRecording.record(shading, CountingRenderer()))
    }

    /** Stamps small bitmaps, as the textured pens do: beside the points if the pen is tilted. */
    private object StampingRenderer : StrokeRenderer {
        override fun drawStroke(
            canvas: Canvas, stroke: Stroke, offset: Offset
        ): AppResult<Unit, DomainError> {
            canvas.withTranslation(offset.x, offset.y) {
                for (point in stroke.points) {
                    val stamp = createBitmap(4, 3)
                    stamp[0, 0] = stroke.color
                    stamp[2, 1] = stroke.color
                    val beside = if (point.tiltX == 0) 0f else 3 * stroke.size
                    drawBitmap(stamp, floor(point.x), floor(point.y) + beside, null)
                    stamp.recycle()
                }
            }
            return AppResult.Success(Unit)
        }
    }

    private fun assertLooksAsDrawnBy(penRenderer: StrokeRenderer) {
        val recorder = StrokeRecorder(penRenderer)
        val written = stroke()
        // A Float holds these fractions exactly: rounding could shade a pixel at the edge differently.
        val moved = offsetStroke(written, Offset(20.25f, 30.5f))
        val upsideDown = moved.copy(
            points = moved.points.map { it.copy(y = moved.top + moved.bottom - it.y) }.toStrokePoints()
        )
        val thicker = upsideDown.copy(size = 14f)
        val grey = thicker.copy(color = Color.rgb(40, 40, 40))
        val edits = listOf(
            "written" to written, "moved" to moved, "upside down" to upsideDown,
            "thicker" to thicker, "grey" to grey,
        )
        for ([edit, stroke] in edits) {
            val byPen = render { canvas, offset -> penRenderer.drawStroke(canvas, stroke, offset) }
            assertTrue("the pen draws", difference(byPen, white) > 200)
            val difference = difference(byPen, recorder.render(listOf(stroke)))
            assertTrue("$edit: $difference", difference <= MAX_DIFFERENCE)
        }
    }

    @Test
    fun strokeMovedAndBack_isNotRecordedAgain() {
        val pen = CountingRenderer()
        val recorder = StrokeRecorder(pen)
        val written = stroke()
        // Rounds the coordinates, as most moves do.
        val moved = offsetStroke(written, Offset(20.3f, 30.7f))
        for (stroke in listOf(written, moved, written)) recorder.render(listOf(stroke))
        assertEquals(1, pen.runs.get())
    }

    @Test
    fun quickPen_runsAtEveryDraw() {
        val pen = CountingRenderer()
        val recorder = StrokeRecorder(pen)
        val strokes = listOf(stroke(Pen.BALLPEN))
        repeat(3) { recorder.render(strokes) }
        assertEquals(3, pen.runs.get())
    }

    @Test
    fun strokeWhosePenFailed_isDrawnAtTheNextDraw() = runBlocking {
        val pen = CountingRenderer(failures = 1)
        val recorder = StrokeRecorder(pen)
        val strokes = listOf(stroke())

        recorder.recordAhead(strokes, areaInView)
        repeat(2) { assertTrue("drawn", difference(recorder.render(strokes), white) > 200) }
        assertEquals("one more run after the failed one", 2, pen.runs.get())
    }

    @Test
    fun strokesThatDontFit_dontPushTheOthersOut() = runBlocking {
        val pen = CountingRenderer()
        // Larger than all the memory.
        val shading = stroke(Pen.PENCIL).copy(bottom = 9000f)
        val strokes = listOf(shading) + List(3) { stroke() }
        val recorder = StrokeRecorder(pen, maxBytes = 2 * StrokeRecording.bytesFor(strokes.last()).toInt())

        recorder.recordAhead(strokes, areaInView)
        assertEquals("the shading and the last one don't fit", 2, pen.runs.getAndSet(0))
        repeat(3) { recorder.render(strokes) }
        assertEquals("only these two run the pen, at every draw", 6, pen.runs.get())
    }

    @Test
    fun pagesDrawnTogether_dontPushEachOthersStrokesOut() {
        val pen = CountingRenderer()
        val pages = List(2) { List(2) { stroke() } }
        val recorder = StrokeRecorder(pen, maxBytes = 3 * StrokeRecording.bytesFor(stroke()).toInt())
        val runs = List(3) {
            val room = recorder.Room()
            for (strokes in pages) render { canvas, offset -> recorder.drawStrokes(canvas, strokes, offset, room) }
            pen.runs.getAndSet(0)
        }
        assertEquals("then only the one that doesn't fit", listOf(4, 1, 1), runs)
    }

    @Test
    fun recordAhead_startsWithTheNearestStrokes_onWhicheverPage() = runBlocking {
        val pen = CountingRenderer()
        // The second page's coordinates are 5000 off those of the first.
        val [below, beside, inView, nearOnNext] =
            listOf(Offset(0f, 3000f), Offset(3000f, 0f), Offset.Zero, Offset(0f, 5300f))
                .map { offsetStroke(stroke(), it) }
        val areaOnNext = Rect(areaInView).apply { offset(0, 5000) }
        val recorder = StrokeRecorder(pen, maxBytes = 2 * StrokeRecording.bytesFor(inView).toInt())

        recorder.recordAhead(listOf(listOf(below, beside, inView) to areaInView, listOf(nearOnNext) to areaOnNext))
        recorder.render(listOf(nearOnNext, inView))
        assertEquals("no run beyond the two ahead", 2, pen.runs.get())
    }

    @Test(timeout = 60_000)
    fun strokeDrawnWhileItWaits_isNotRecordedAgain() = runBlocking {
        val here = Thread.currentThread()
        val recording = CountDownLatch(1)
        val lastDrawn = CountDownLatch(1)
        val pen = CountingRenderer(onRun = {
            if (Thread.currentThread() != here) {
                recording.countDown()
                lastDrawn.await()
            }
        })
        val recorder = StrokeRecorder(pen)
        val strokes = List(5) { stroke() }

        val ahead = launch(Dispatchers.Default) { recorder.recordAhead(strokes, areaInView) }
        recording.await()
        recorder.render(strokes.takeLast(1))
        lastDrawn.countDown()
        ahead.join()
        assertEquals("each stroke once", strokes.size, pen.runs.get())
    }

    /** With the whole view: what a tilted pencil shades outside its stroke's bounds belongs to the stroke. */
    @Test(timeout = 60_000)
    fun shadeOutsideTheBounds_isDrawnAndErasedWithItsStroke() = runBlocking {
        mockkObject(OnyxStrokeRenderer) {
            every { OnyxStrokeRenderer.drawStroke(any(), any(), any()) } answers {
                StampingRenderer.drawStroke(firstArg(), secondArg(), thirdArg())
            }
            SheetPageViews(ApplicationProvider.getApplicationContext()).use { views ->
                val pageId = views.seedPage(sheet = null)
                val page = views.open(pageId, width = 400, height = 400)
                val history = History(page, views.data.appEventBus)
                val stroke = offsetStroke(stroke(Pen.PENCIL, tilt = 60), Offset(-950f, -1950f))
                val belowIt = Rect(0, stroke.bottom.toInt() + 1, 400, 400)
                fun shown() = page.windowedBitmap.copy(Bitmap.Config.ARGB_8888, false)
                onMain {
                    val empty = shown()
                    val drawn = handleDraw(page, history, stroke.size, stroke.color, stroke.pen, stroke.points)
                    val withStroke = shown()
                    assertTrue("the area to post reaches below the stroke", drawn!!.bottom > belowIt.top)
                    assertTrue(page.redrawIfLoaded())
                    assertTrue("drawn", withStroke.sameAs(shown()))
                    page.drawAreaScreenCoordinates(belowIt)
                    assertTrue("a part drawn again", withStroke.sameAs(shown()))

                    val throughIt = listOf(SimplePointF(50f, 150f), SimplePointF(350f, 150f))
                    assertNotNull(handleErase(page, history, throughIt, Eraser.PEN))
                    assertTrue("erased", empty.sameAs(shown()))
                    history.undo()
                    assertTrue("undone", withStroke.sameAs(shown()))
                }
            }
        }
    }

    /** With the whole view: a page's slow pens run while it opens, and never on the main thread. */
    @Test(timeout = 60_000)
    fun openedPage_runsTheSlowPenOnce_offTheMainThread() = runBlocking {
        val runsOnMain = AtomicInteger()
        val runsInBackground = AtomicInteger()
        mockkObject(OnyxStrokeRenderer) {
            every { OnyxStrokeRenderer.drawStroke(any(), any(), any()) } answers {
                (if (Looper.getMainLooper().isCurrentThread) runsOnMain else runsInBackground).incrementAndGet()
                AppResult.Success(Unit)
            }
            SheetPageViews(ApplicationProvider.getApplicationContext()).use { views ->
                val pageId = views.seedPage(sheet = null)
                views.data.db.strokeDao().create(testStroke(pageId).copy(pen = Pen.FOUNTAIN))
                val page = views.open(pageId, width = 400, height = 600)
                onMain { assertTrue(page.redrawIfLoaded()) }
            }
        }
        assertEquals("on the main thread", 0, runsOnMain.get())
        assertEquals("in the background", 1, runsInBackground.get())
    }
}
