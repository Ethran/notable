package com.ethran.notable.editor.drawing

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.createBitmap
import androidx.core.graphics.get
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.editor.drawing.onyx.OnyxStrokeRenderer
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.DomainError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.sin

// Of 255. The edges of a stroke may differ a little, since a recording is moved to its place by itself. A tenth of a
// pixel off its place it would differ by about 25.
private const val SHADE = 8

/** A stroke played back looks as its pen draws it, and the pen runs once for it. */
@RunWith(AndroidJUnit4::class)
class StrokeRecordingsTest {

    private fun stroke(pen: Pen, size: Float = 8f): Stroke {
        val points = List(60) { i ->
            StrokePoint(x = 1000f + 5 * i, y = 2100f + 60 * sin(i / 6f), pressure = 0.2f + 0.6f * abs(sin(i / 11f)))
        }
        return Stroke(
            pageId = "test-page", pen = pen, size = size, maxPressure = 1, points = points,
            top = points.minOf { it.y } - size, bottom = points.maxOf { it.y } + size,
            left = points.minOf { it.x } - size, right = points.maxOf { it.x } + size,
        )
    }

    private fun StrokeRenderer.render(stroke: Stroke): Bitmap = createBitmap(300, 200).also {
        val canvas = Canvas(it)
        canvas.drawColor(Color.WHITE)
        canvas.scale(0.83f, 0.83f)
        drawStroke(canvas, stroke, Offset(-990.4f, -2000.7f))
    }

    private fun largestDifference(a: Bitmap, b: Bitmap): Int = (0 until a.height).maxOf { y ->
        (0 until a.width).maxOf { x -> abs(Color.red(a[x, y]) - Color.red(b[x, y])) }
    }

    @Test
    fun playedBack_looksAsThePenDrawsIt() {
        for (pen in listOf(Pen.FOUNTAIN, Pen.CALLIGRAPHY)) {
            val recordings = StrokeRecordings(OnyxStrokeRenderer)
            val stroke = stroke(pen)
            val drawn = OnyxStrokeRenderer.render(stroke)
            assertTrue("$pen draws", largestDifference(drawn, createBitmap(300, 200).apply { eraseColor(Color.WHITE) }) > 200)
            repeat(2) { assertTrue("$pen, time $it", largestDifference(drawn, recordings.render(stroke)) <= SHADE) }

            val edited = stroke.copy(size = 20f)
            val editedAndDrawn = OnyxStrokeRenderer.render(edited)
            assertTrue("$pen, edited", largestDifference(editedAndDrawn, recordings.render(edited)) <= SHADE)
        }
    }

    @Test
    fun aPenRunsOnceForAStroke_andAgainIfItFailed() {
        var runs = 0
        var works = false
        val recordings = StrokeRecordings(object : StrokeRenderer {
            override fun recordedSize(stroke: Stroke) = 100
            override fun drawStroke(canvas: Canvas, stroke: Stroke, offset: Offset): AppResult<Unit, DomainError> {
                runs++
                return if (works) AppStrokeRenderer.drawStroke(canvas, stroke, offset)
                else AppResult.Error(DomainError.DrawingError("test"))
            }
        })
        val stroke = stroke(Pen.BALLPEN)
        recordings.render(stroke)
        works = true
        runs = 0
        val first = recordings.render(stroke)
        val second = recordings.render(stroke)
        assertEquals(1, runs)
        assertTrue(first.sameAs(second))
        assertTrue(largestDifference(AppStrokeRenderer.render(stroke), second) <= SHADE)
    }
}
