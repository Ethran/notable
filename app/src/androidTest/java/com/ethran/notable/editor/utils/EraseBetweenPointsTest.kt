package com.ethran.notable.editor.utils

import android.graphics.Paint
import android.graphics.Path
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.model.SimplePointF
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * The eraser hits a stroke where its line runs, not only near its stored points. A stroke can have
 * few points far apart: a Xournal++ ruler line is imported with its two ends only.
 */
@RunWith(AndroidJUnit4::class)
class EraseBetweenPointsTest {

    private val line = twoPointStroke(SimplePointF(100f, 500f), SimplePointF(1100f, 500f))

    @Test
    fun erasingAcrossTheMiddleOfATwoPointLine_hitsIt() {
        val hit = selectStrokesFromPath(listOf(line), eraserSwath(SimplePointF(600f, 400f), SimplePointF(600f, 600f)))
        assertEquals(listOf(line.id), hit.map { it.id })
    }

    @Test
    fun erasingBesideTheLine_missesIt() {
        val hit = selectStrokesFromPath(listOf(line), eraserSwath(SimplePointF(600f, 300f), SimplePointF(600f, 450f)))
        assertEquals(emptyList<String>(), hit.map { it.id })
    }

    /** The area a pen eraser drag covers, built as handleErase builds it. */
    private fun eraserSwath(vararg points: SimplePointF): Path {
        val paint = Paint().apply {
            strokeWidth = ERASER_SWATH_WIDTH
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        return Path().also { paint.getFillPath(pointsToPath(points.toList()), it) }
    }

    private fun twoPointStroke(start: SimplePointF, end: SimplePointF): Stroke {
        val points = listOf(start, end).map { StrokePoint(x = it.x, y = it.y, pressure = 0.5f) }
        return Stroke(
            id = UUID.randomUUID().toString(),
            size = 3f,
            pen = Pen.BALLPEN,
            maxPressure = 1,
            top = points.minOf { it.y },
            bottom = points.maxOf { it.y },
            left = points.minOf { it.x },
            right = points.maxOf { it.x },
            points = points,
            pageId = "page",
        )
    }
}
