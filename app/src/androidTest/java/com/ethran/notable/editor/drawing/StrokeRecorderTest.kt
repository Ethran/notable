package com.ethran.notable.editor.drawing

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.createBitmap
import androidx.core.graphics.get
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.toStrokePoints
import com.ethran.notable.editor.drawing.onyx.OnyxStrokeRenderer
import com.ethran.notable.editor.utils.Pen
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
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.sin

private const val POINTS = 60

// Of 255. A recording is moved to its place as a whole, which may shade an edge one step
// differently, and Android 11 knows only 16 steps. A tenth of a pixel off its place, a stroke
// would differ by about 25.
private const val MAX_DIFFERENCE = 16

/** A stroke drawn from its recording looks as its pen draws it, and the slow pen runs only once. */
@RunWith(AndroidJUnit4::class)
class StrokeRecorderTest {

    private val areaInView = Rect(990, 2000, 1351, 2241)
    private val white = createBitmap(300, 200).apply { eraseColor(Color.WHITE) }

    private fun stroke(pen: Pen = Pen.FOUNTAIN): Stroke {
        val points = List(POINTS) { i ->
            StrokePoint(x = 1000f + 5 * i, y = 2100f + 60 * sin(i / 6f), pressure = 0.2f + 0.6f * abs(sin(i / 11f)))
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

    private fun difference(a: Bitmap, b: Bitmap): Int = (0 until a.height).maxOf { y ->
        (0 until a.width).maxOf { x -> abs(Color.red(a[x, y]) - Color.red(b[x, y])) }
    }

    /** Draws every stroke like a ballpoint, but fails the first [failures] runs. Counts its runs. */
    private class CountingRenderer(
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
            return AppStrokeRenderer.drawStroke(canvas, stroke, offset)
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
        for ((edit, stroke) in edits) {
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
        val strokes = List(3) { stroke() }
        val recorder = StrokeRecorder(pen, maxBytes = 2 * StrokeRecording.bytesFor(strokes[0]))

        recorder.recordAhead(strokes, areaInView)
        assertEquals("the third doesn't fit", 2, pen.runs.getAndSet(0))
        repeat(3) { recorder.render(strokes) }
        assertEquals("only the third runs the pen, at every draw", 3, pen.runs.get())
    }

    @Test
    fun recordAhead_startsWithTheNearestStrokes() = runBlocking {
        val pen = CountingRenderer()
        val (below, beside, near, inView) =
            listOf(Offset(0f, 3000f), Offset(3000f, 0f), Offset(0f, 300f), Offset.Zero)
                .map { offsetStroke(stroke(), it) }
        val recorder = StrokeRecorder(pen, maxBytes = 2 * StrokeRecording.bytesFor(inView))

        recorder.recordAhead(listOf(below, beside, near, inView), areaInView)
        recorder.render(listOf(near, inView))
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
