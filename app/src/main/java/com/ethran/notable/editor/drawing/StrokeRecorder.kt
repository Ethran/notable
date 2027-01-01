package com.ethran.notable.editor.drawing

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.core.util.lruCache
import com.ethran.notable.data.db.Stroke
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.time.measureTime

// The recordings are outside the heap; its limit only tells how much memory the device has to spare.
// On a Note Air 4C this is 64 MiB, about 3,400 strokes of a fountain pen or 1,400 of a pencil.
private val MAX_BYTES = (Runtime.getRuntime().maxMemory() / 8).toInt()

// The fastest: 300 strokes take 390 ms on a Note Air 4C, with one worker 719 ms, with three 448 ms.
private const val WORKERS = 2

/**
 * Draws the strokes of a view and records those of slow pens ([StrokeStyle.worthRecording]): such a
 * pen runs once for each stroke, and after that the [StrokeRecording] is drawn, as long as there is
 * memory for it. The other pens run every time. Can be used from any thread.
 *
 * @property penRenderer Runs the pens.
 * @property maxBytes About how much memory the recordings may take together.
 */
internal class StrokeRecorder(
    private val penRenderer: StrokeRenderer,
    private val maxBytes: Int = MAX_BYTES,
) {
    private val log = ShipBook.getLogger("StrokeRecorder")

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
            if (recording != null) recording.draw(canvas, stroke, offset)
            else penRenderer.drawStroke(canvas, stroke, offset)
        }
    }

    /**
     * Records [strokes], as many as fit in memory, on background threads and returns when they are
     * done, so that drawing them doesn't run a slow pen. Those in [areaInView] come first, then the
     * nearest to it.
     */
    suspend fun recordAhead(strokes: List<Stroke>, areaInView: Rect) =
        recordMissing(nearestFirst(strokes, areaInView))

    /**
     * [recordAhead] for a page that is shown already: after that it merges the shapes in the recordings
     * of [strokes] ([StrokeRecording.merged]), which takes about 6 ms a stroke on a Note Air 4C.
     */
    suspend fun recordAndMerge(strokes: List<Stroke>, areaInView: Rect) {
        val nearestFirst = nearestFirst(strokes, areaInView)
        recordMissing(nearestFirst)
        // A snapshot, because a lookup would mark each recording as drawn just now.
        val recorded = recordings.snapshot()
        for (stroke in nearestFirst) {
            currentCoroutineContext().ensureActive()
            val recording = recorded.remove(stroke.id) ?: continue
            val merged = recording.merged() ?: continue
            // Dropped or replaced in the meantime, it stays so: back in, it would push out others.
            synchronized(recordings) {
                if (recordings[stroke.id] === recording) recordings.put(stroke.id, merged)
            }
        }
    }

    private fun nearestFirst(strokes: List<Stroke>, areaInView: Rect): List<Stroke> =
        worthRecording(strokes).sortedBy { it.distanceFrom(areaInView) }

    private suspend fun recordMissing(strokes: List<Stroke>) {
        val missing = toRecord(strokes)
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

    // Only slow pens. A see-through pencil or charcoal would get a wrong colour from its recording.
    private fun worthRecording(strokes: List<Stroke>): List<Stroke> = strokes.filter {
        StrokeStyleRegistry.forPen(it.pen)?.worthRecording == true &&
            (Color.alpha(it.color) == 255 || !it.pen.isTextured)
    }

    /**
     * Which of [strokes] to record now: of those that fit in memory together, chosen from the first
     * to the last, the ones without a recording. Recording more would make them push each other out
     * at every draw.
     */
    private fun toRecord(strokes: List<Stroke>): List<Stroke> {
        var free = maxBytes.toLong()
        return strokes.filter { stroke ->
            // The lookup also marks a recording as in use, so that the new ones don't push it out.
            val recording = recordingOf(stroke)
            val bytes = recording?.bytes?.toLong() ?: StrokeRecording.bytesFor(stroke)
            val fits = bytes <= free
            if (fits) free -= bytes else recordings.remove(stroke.id)
            fits && recording == null
        }
    }

    private fun recordingOf(stroke: Stroke): StrokeRecording? =
        recordings[stroke.id]?.takeIf { it.shows(stroke) }

    /**
     * Records [stroke], unless another thread has done it in the meantime or is at it now. If this
     * fails, the stroke stays without a recording, so its next draw runs the pen again.
     */
    private fun record(stroke: Stroke) {
        if (!inProgress.add(stroke.id)) return
        try {
            if (recordingOf(stroke) != null) return
            val recording = StrokeRecording.record(stroke, penRenderer) ?: return
            recordings.put(stroke.id, recording)
        } finally {
            inProgress -= stroke.id
        }
    }
}

/** How far [area] has to move, sideways and up or down, to reach this stroke; 0 if it is there. */
private fun Stroke.distanceFrom(area: Rect): Float =
    maxOf(area.left - right, left - area.right, 0f) + maxOf(area.top - bottom, top - area.bottom, 0f)
