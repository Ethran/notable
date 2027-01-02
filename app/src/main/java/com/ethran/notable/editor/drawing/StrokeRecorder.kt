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
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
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

    // All that is recorded ahead at a time shares them: a strip loads several pages at once.
    private val workers = Dispatchers.Default.limitedParallelism(WORKERS)

    /**
     * Draws [strokes] moved by [offset], each over the ones before it. Strokes of several pages that show
     * together are drawn with the same [budget].
     */
    fun drawStrokes(canvas: Canvas, strokes: List<Stroke>, offset: Offset, budget: RecordingBudget = RecordingBudget()) {
        budget.toRecord(worthRecording(strokes)).forEach(::record)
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
    suspend fun recordAhead(strokes: List<Stroke>, areaInView: Rect) = recordAhead(listOf(strokes to areaInView))

    /** Whether drawing [strokes] runs no slow pen. */
    fun isRecorded(strokes: List<Stroke>): Boolean = worthRecording(strokes).all { recordingOf(it) != null }

    /** [recordAhead] for the strokes of several [pages], each with the area in view in the coordinates of its page. */
    suspend fun recordAhead(pages: List<Pair<List<Stroke>, Rect>>) = recordInOrder(nearestFirst(pages))

    private suspend fun recordInOrder(strokes: List<Stroke>) {
        val missing = RecordingBudget().toRecord(strokes)
        if (missing.isEmpty()) return
        val waiting = ConcurrentLinkedQueue(missing)
        val time = measureTime {
            coroutineScope {
                repeat(WORKERS) {
                    launch(workers) {
                        while (true) {
                            record(waiting.poll() ?: break)
                            // Lets the other calls take turns, and ends here once cancelled.
                            yield()
                        }
                    }
                }
            }
        }
        log.d("Recorded ${missing.size} strokes in ${time.inWholeMilliseconds} ms")
    }

    /**
     * [recordAhead] for a page that is shown already: after that it merges the shapes in the recordings
     * of [strokes] ([StrokeRecording.merged]), which takes about 6 ms a stroke on a Note Air 4C.
     */
    suspend fun recordAndMerge(strokes: List<Stroke>, areaInView: Rect) = recordAndMerge(listOf(strokes to areaInView))

    /** The same for the strokes of several [pages], as in [recordAhead]. */
    suspend fun recordAndMerge(pages: List<Pair<List<Stroke>, Rect>>) {
        val strokes = nearestFirst(pages)
        recordInOrder(strokes)
        // A snapshot, because a lookup would mark each recording as drawn just now.
        val recorded = recordings.snapshot()
        for (stroke in strokes) {
            currentCoroutineContext().ensureActive()
            val recording = recorded.remove(stroke.id) ?: continue
            val merged = recording.merged() ?: continue
            // Dropped or replaced in the meantime, it stays so: back in, it would push out others.
            synchronized(recordings) {
                if (recordings[stroke.id] === recording) recordings.put(stroke.id, merged)
            }
        }
    }

    /** The strokes of [pages] that are worth recording, those in view first. */
    private fun nearestFirst(pages: List<Pair<List<Stroke>, Rect>>): List<Stroke> = pages
        .flatMap { [strokes, areaInView] -> worthRecording(strokes).map { it to it.distanceFrom(areaInView) } }
        .sortedBy { [_, distance] -> distance }
        .map { [stroke, _] -> stroke }

    // Only slow pens, and only opaque ink: see-through ink could get a wrong colour from its recording.
    private fun worthRecording(strokes: List<Stroke>): List<Stroke> = strokes.filter {
        StrokeStyleRegistry.forPen(it.pen)?.worthRecording == true && Color.alpha(it.color) == 255
    }

    /**
     * The memory for the recordings of strokes that show together. Were it counted anew for each of
     * several pages, two full ones would push each other's recordings out at every draw.
     */
    inner class RecordingBudget {
        private var free = maxBytes.toLong()

        /**
         * Which of [strokes] to record now: of those that still fit, chosen from the first to the last,
         * the ones without a recording. Recording more would make them push each other out at every draw.
         */
        fun toRecord(strokes: List<Stroke>): List<Stroke> = strokes.filter { stroke ->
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
