package com.ethran.notable.editor.drawing

import android.graphics.Canvas
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.core.util.lruCache
import com.ethran.notable.data.db.Stroke
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.time.measureTime

// About 4,000 strokes of a fountain pen.
private const val MAX_BYTES = 32 * 1024 * 1024

// Only two: loading and saving pages need the processor too.
private const val WORKERS = 2

/**
 * Draws the strokes of a view, which shows the same ones again and again. A slow pen
 * ([StrokeStyle.worthRecording]) runs once for each stroke; after that its [StrokeRecording] is
 * drawn, as long as there is memory for it. The other pens run every time. Can be used from any
 * thread.
 *
 * @property penRenderer Runs the pens.
 * @property maxBytes About how much memory the recordings may take together.
 */
internal class RecordingStrokeRenderer(
    private val penRenderer: StrokeRenderer,
    private val maxBytes: Int = MAX_BYTES,
) {
    private val log = ShipBook.getLogger("RecordingStrokeRenderer")

    // By stroke id. Once it is full, those not drawn for the longest time are dropped.
    private val recordings =
        lruCache<String, StrokeRecording>(maxBytes, sizeOf = { _, recording -> recording.bytes })

    // The ids of the strokes that are being recorded right now.
    private val inProgress: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Draws [strokes] moved by [offset], each over the ones before it. */
    fun drawStrokes(canvas: Canvas, strokes: List<Stroke>, offset: Offset) {
        toRecord(worthRecording(strokes)).forEach(::record)
        for (stroke in strokes) {
            val recording = recordingOf(stroke)
            if (recording != null) recording.draw(canvas, offset)
            else penRenderer.drawStroke(canvas, stroke, offset)
        }
    }

    /**
     * Records [strokes], as many as fit in memory, on background threads and returns when they are
     * done, so that drawing them doesn't run a slow pen. Those level with [areaInView] come first,
     * then the nearest above and below it.
     */
    suspend fun recordAhead(strokes: List<Stroke>, areaInView: Rect) {
        val nearestFirst = worthRecording(strokes).sortedBy { it.distanceFrom(areaInView) }
        val missing = toRecord(nearestFirst)
        if (missing.isEmpty()) return
        val waiting = ConcurrentLinkedQueue(missing)
        val time = measureTime {
            coroutineScope {
                repeat(WORKERS) {
                    launch(Dispatchers.Default) { while (isActive) record(waiting.poll() ?: break) }
                }
            }
        }
        log.d("Recorded ${missing.size} strokes in ${time.inWholeMilliseconds} ms")
    }

    private fun worthRecording(strokes: List<Stroke>): List<Stroke> =
        strokes.filter { StrokeStyleRegistry.forPen(it.pen)?.worthRecording == true }

    /**
     * Which of [strokes] to record now: of the first ones that fit in memory together, those without
     * a recording. Recording more would make them push each other out at every draw.
     */
    private fun toRecord(strokes: List<Stroke>): List<Stroke> {
        var bytes = 0
        return strokes
            .takeWhile { stroke ->
                bytes += StrokeRecording.bytesFor(stroke)
                bytes <= maxBytes
            }
            // Each lookup also marks a recording as in use, so that the new ones don't push it out.
            .filter { recordingOf(it) == null }
    }

    private fun recordingOf(stroke: Stroke): StrokeRecording? =
        recordings[stroke.id]?.takeIf { it.isOf(stroke) }

    /** Records [stroke], unless another thread has done it in the meantime or is at it now. */
    private fun record(stroke: Stroke) {
        if (!inProgress.add(stroke.id)) return
        if (recordingOf(stroke) == null) recordings.put(stroke.id, StrokeRecording(stroke, penRenderer))
        inProgress -= stroke.id
    }
}

/** How far [area] has to move up or down to reach the height of this stroke; 0 if it needn't. */
private fun Stroke.distanceFrom(area: Rect): Float = maxOf(area.top - bottom, top - area.bottom, 0f)
