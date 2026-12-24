package com.ethran.notable.editor.drawing

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.createBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.toStrokePoints
import com.ethran.notable.editor.drawing.onyx.OnyxStrokeRenderer
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.io.drawPreview
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies [OnyxStrokeRenderer] and [drawPreview] across every persisted pen when called
 * concurrently from multiple threads (as happens when `TilePreviews` renders previews on
 * background threads alongside live UI canvas draws).
 */
@RunWith(AndroidJUnit4::class)
class OnyxStrokeRendererConcurrencyTest {

    private val allPens = listOf(
        Pen.BALLPEN,
        Pen.FOUNTAIN,
        Pen.BRUSH,
        Pen.MARKER,
        Pen.PENCIL,
        Pen.CHARCOAL,
        Pen.CALLIGRAPHY,
    )

    private fun sampleStroke(pen: Pen): Stroke {
        val size = if (pen == Pen.MARKER) 30f else 12f
        val color = if (pen == Pen.MARKER) 0xFFFFFF00.toInt() else Color.BLACK
        val points = (0..24).map { i ->
            StrokePoint(
                x = 40f + i * 12f,
                y = 120f + (if (i % 2 == 0) -6f else 6f),
                pressure = 0.25f + 0.65f * (i / 24f),
                tiltX = 10,
                tiltY = 15,
            )
        }
        return Stroke(
            size = size,
            pen = pen,
            color = color,
            top = points.minOf { it.y } - size,
            bottom = points.maxOf { it.y } + size,
            left = points.minOf { it.x } - size,
            right = points.maxOf { it.x } + size,
            points = points.toStrokePoints(),
            pageId = "concurrency-test",
            maxPressure = 1,
        )
    }

    private fun renderFull(stroke: Stroke): Bitmap {
        val bitmap = createBitmap(400, 240)
        val canvas = Canvas(bitmap)
        OnyxStrokeRenderer.drawStroke(canvas, stroke, Offset.Zero)
        return bitmap
    }

    private fun nonTransparentPixels(bitmap: Bitmap): Int {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return pixels.count { Color.alpha(it) > 0 }
    }

    @Test
    fun allOnyxPensRenderSafelyUnderConcurrentFullAndPreviewDraws() {
        val previewRect = Rect(0, 0, 400, 240)
        val strokes = allPens.associateWith { sampleStroke(it) }

        // Single-threaded baselines (full + 1/4-scale preview), checking determinism and visibility.
        data class Baseline(val fullPixels: Int, val previewPixels: Int, val fullDet: Bitmap?, val previewDet: Bitmap?)
        val baselines = strokes.mapValues { (pen, stroke) ->
            val full1 = renderFull(stroke)
            val full2 = renderFull(stroke)
            val fullCount = nonTransparentPixels(full1)
            assertTrue("$pen full render produced no ink", fullCount > 0)
            val fullDet = if (full1.sameAs(full2)) full1 else null
            if (fullDet == null) full1.recycle()
            full2.recycle()

            val prev1 = drawPreview(previewRect, listOf(stroke))
            val prev2 = drawPreview(previewRect, listOf(stroke))
            val prevCount = nonTransparentPixels(prev1)
            assertTrue("$pen preview render produced no ink", prevCount > 0)
            val prevDet = if (prev1.sameAs(prev2)) prev1 else null
            if (prevDet == null) prev1.recycle()
            prev2.recycle()

            Baseline(fullCount, prevCount, fullDet, prevDet)
        }

        val threadCount = 3
        val rounds = 15
        val barrier = CyclicBarrier(threadCount)
        val failures = CopyOnWriteArrayList<String>()

        try {
            val workers = List(threadCount) { workerId ->
                thread(name = "onyx-render-test-$workerId") {
                    try {
                        repeat(rounds) { round ->
                            for (pen in allPens) {
                                val stroke = strokes.getValue(pen)
                                val expected = baselines.getValue(pen)
                                barrier.await()
                                if ((workerId + round) % 2 == 0) {
                                    val rendered = renderFull(stroke)
                                    try {
                                        val det = expected.fullDet
                                        if (det != null) {
                                            if (!rendered.sameAs(det)) {
                                                failures += "$pen full mismatch on worker $workerId round $round"
                                            }
                                        } else {
                                            val count = nonTransparentPixels(rendered)
                                            if (count < expected.fullPixels / 2) {
                                                failures += "$pen full ink dropped ($count vs ${expected.fullPixels})"
                                            }
                                        }
                                    } finally {
                                        rendered.recycle()
                                    }
                                } else {
                                    val rendered = drawPreview(previewRect, listOf(stroke))
                                    try {
                                        val det = expected.previewDet
                                        if (det != null) {
                                            if (!rendered.sameAs(det)) {
                                                failures += "$pen preview mismatch on worker $workerId round $round"
                                            }
                                        } else {
                                            val count = nonTransparentPixels(rendered)
                                            if (count < expected.previewPixels / 2) {
                                                failures += "$pen preview ink dropped ($count vs ${expected.previewPixels})"
                                            }
                                        }
                                    } finally {
                                        rendered.recycle()
                                    }
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        failures += "worker $workerId threw ${t.javaClass.simpleName}: ${t.message}"
                    }
                }
            }
            workers.forEach { it.join() }
        } finally {
            baselines.values.forEach {
                it.fullDet?.recycle()
                it.previewDet?.recycle()
            }
        }

        assertTrue(
            "Concurrent Onyx rendering failures (${failures.size}): " + failures.take(10).joinToString("; "),
            failures.isEmpty(),
        )
    }
}
