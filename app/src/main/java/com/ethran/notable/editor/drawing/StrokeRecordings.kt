package com.ethran.notable.editor.drawing

import android.graphics.Canvas
import android.graphics.Picture
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.withTranslation
import com.ethran.notable.data.db.Stroke
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.time.measureTime

// All recordings together, by [StrokeRenderer.recordedSize]: about 5,000 strokes of a fountain pen.
private const val MAX_BYTES = 32L * 1024 * 1024

// Strokes recorded in one go: few, so that a page let go stops soon.
private const val BATCH = 16

// Two strokes at a time each, for all pages. What is on the screen doesn't wait for the rest.
private val forScreen = Dispatchers.Default.limitedParallelism(2)
private val forLater = Dispatchers.Default.limitedParallelism(2)

/**
 * Draws strokes as [renderer] does, but has it draw each one only once: into a recording, which is
 * played back from then on. An Onyx pen takes about 2 ms for a stroke each time it runs, a playback
 * less than a tenth of that. For any thread.
 */
class StrokeRecordings(
    private val renderer: StrokeRenderer = StrokeRenderers.current,
    maxBytes: Long = MAX_BYTES,
) : StrokeRenderer {
    private val log = ShipBook.getLogger("StrokeRecordings")

    /** What was drawn, with the page point ([left], [top]) at its top left corner. */
    private class Recording(val picture: Picture, val left: Int, val top: Int)

    private val recordings = StrokeCache<Recording>(maxBytes)

    override fun recordedSize(stroke: Stroke): Int? = renderer.recordedSize(stroke)

    @IgnorableReturnValue
    override fun drawStroke(canvas: Canvas, stroke: Stroke, offset: Offset): Boolean {
        val recording = recordings[stroke] ?: newRecording(stroke)
            ?: return renderer.drawStroke(canvas, stroke, offset)
        canvas.withTranslation(offset.x + recording.left, offset.y + recording.top) {
            drawPicture(recording.picture)
        }
        return true
    }

    /**
     * Records those of [strokes] that aren't yet, in that order and as far as there is room, so that drawing
     * them is quick. [onScreen]: they are about to be drawn. Returns how many it recorded.
     */
    @IgnorableReturnValue
    suspend fun record(strokes: List<Stroke>, onScreen: Boolean): Int {
        val recorded = AtomicInteger()
        val time = measureTime {
            coroutineScope {
                for (batch in strokes.chunked(BATCH)) launch(if (onScreen) forScreen else forLater) {
                    for (stroke in batch) {
                        ensureActive()
                        if (recordings[stroke] == null && newRecording(stroke) != null) recorded.incrementAndGet()
                    }
                }
            }
        }
        if (recorded.get() > 0)
            log.d("Recorded $recorded of ${strokes.size} strokes in $time, ${recordings.size / 1024} KiB in all")
        return recorded.get()
    }

    /** The recordings of the pages [pageIds] stay; the others go once there is no more room. */
    fun keep(pageIds: Set<String>) = recordings.keep(pageIds)

    fun clear() = recordings.clear()

    /** Null, and nothing kept, if [stroke] isn't worth it, there is no room, or drawing it failed. */
    private fun newRecording(stroke: Stroke): Recording? {
        val size = renderer.recordedSize(stroke)?.takeIf(recordings::makeRoom) ?: return null
        // Ink may go a little over the stroke's bounds.
        val margin = ceil(stroke.size).toInt()
        val left = floor(stroke.left).toInt() - margin
        val top = floor(stroke.top).toInt() - margin
        val picture = Picture()
        val canvas = picture.beginRecording(
            ceil(stroke.right).toInt() + margin - left, ceil(stroke.bottom).toInt() + margin - top,
        )
        val drawn = renderer.drawStroke(canvas, stroke, Offset(-left.toFloat(), -top.toFloat()))
        picture.endRecording()
        return if (drawn) Recording(picture, left, top).also { recordings.put(stroke, it, size) } else null
    }
}
