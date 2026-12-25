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
import com.ethran.notable.editor.drawing.onyx.OnyxStrokeRenderer
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.offsetStroke
import com.ethran.notable.testing.SheetPageViews
import com.ethran.notable.testing.onMain
import com.ethran.notable.testing.testStroke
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
class RecordingStrokeRendererTest {

    private val areaInView = Rect(990, 2000, 1351, 2241)
    private val white = createBitmap(300, 200).apply { eraseColor(Color.WHITE) }

    private fun stroke(pen: Pen = Pen.FOUNTAIN): Stroke {
        val points = List(POINTS) { i ->
            StrokePoint(x = 1000f + 5 * i, y = 2100f + 60 * sin(i / 6f), pressure = 0.2f + 0.6f * abs(sin(i / 11f)))
        }
        val size = 8f
        return Stroke(
            pageId = "test-page", pen = pen, size = size, maxPressure = 1, points = points,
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

    private fun RecordingStrokeRenderer.render(strokes: List<Stroke>): Bitmap =
        render { canvas, offset -> drawStrokes(canvas, strokes, offset) }

    private fun difference(a: Bitmap, b: Bitmap): Int = (0 until a.height).maxOf { y ->
        (0 until a.width).maxOf { x -> abs(Color.red(a[x, y]) - Color.red(b[x, y])) }
    }

    /** Draws every stroke like a ballpoint, and counts how often it was asked to. */
    private class CountingRenderer(private val onRun: () -> Unit = {}) : StrokeRenderer {
        val runs = AtomicInteger()

        override fun drawStroke(canvas: Canvas, stroke: Stroke, offset: Offset) {
            runs.incrementAndGet()
            onRun()
            AppStrokeRenderer.drawStroke(canvas, stroke, offset)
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
        val renderer = RecordingStrokeRenderer(penRenderer)
        val written = stroke()
        val thicker = written.copy(size = 14f)
        for (stroke in listOf(written, thicker)) {
            val byPen = render { canvas, offset -> penRenderer.drawStroke(canvas, stroke, offset) }
            assertTrue("the pen draws", difference(byPen, white) > 200)
            val difference = difference(byPen, renderer.render(listOf(stroke)))
            assertTrue("size ${stroke.size}: $difference", difference <= MAX_DIFFERENCE)
        }
    }

    @Test
    fun quickPen_runsAtEveryDraw() {
        val pen = CountingRenderer()
        val renderer = RecordingStrokeRenderer(pen)
        val strokes = listOf(stroke(Pen.BALLPEN))
        repeat(3) { renderer.render(strokes) }
        assertEquals(3, pen.runs.get())
    }

    @Test
    fun strokesThatDontFit_dontPushTheOthersOut() = runBlocking {
        val pen = CountingRenderer()
        val strokes = List(3) { stroke() }
        val renderer = RecordingStrokeRenderer(pen, maxBytes = 2 * StrokeRecording.bytesFor(strokes[0]))

        renderer.recordAhead(strokes, areaInView)
        assertEquals("the third doesn't fit", 2, pen.runs.getAndSet(0))
        repeat(3) { renderer.render(strokes) }
        assertEquals("only the third runs the pen, at every draw", 3, pen.runs.get())
    }

    @Test
    fun recordAhead_startsWithTheNearestStrokes() = runBlocking {
        val pen = CountingRenderer()
        val (far, near, inView) = listOf(3000f, 300f, 0f).map { offsetStroke(stroke(), Offset(0f, it)) }
        val renderer = RecordingStrokeRenderer(pen, maxBytes = 2 * StrokeRecording.bytesFor(inView))

        renderer.recordAhead(listOf(far, near, inView), areaInView)
        renderer.render(listOf(near, inView))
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
        val renderer = RecordingStrokeRenderer(pen)
        val strokes = List(5) { stroke() }

        val ahead = launch(Dispatchers.Default) { renderer.recordAhead(strokes, areaInView) }
        recording.await()
        renderer.render(strokes.takeLast(1))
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
