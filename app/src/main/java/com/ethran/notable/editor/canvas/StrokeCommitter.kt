package com.ethran.notable.editor.canvas

import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.utils.lineEnds
import com.ethran.notable.editor.utils.handleDraw
import com.ethran.notable.editor.utils.handleErase
import com.ethran.notable.editor.utils.handleScribbleToErase
import com.ethran.notable.editor.utils.handleSelect
import com.ethran.notable.editor.utils.transformToLine
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/**
 * Puts what a pen did into the page: draws, selects or erases, and shows the result. The same for
 * every pen, so it knows nothing of the Onyx SDK. Main thread.
 */
class StrokeCommitter(
    private val drawCanvas: DrawCanvas,
    private val page: PageView,
    private val viewModel: EditorViewModel,
    private val history: History,
    private val coroutineScope: CoroutineScope,
) {
    private val log = ShipBook.getLogger("StrokeCommitter")
    private val toolbarState get() = viewModel.toolbarState.value
    private val rawDrawing get() = drawCanvas.rawDrawing

    private var lastStrokeEndTime: Long = 0

    // The pen is turned off once the page shown is not loaded, but only after the post that a swap
    // makes; what the pen did in between is dropped here.
    private fun takesInput(showing: Long) = showing == page.currentShowing && !page.isReadOnly

    /** Does what the tool in the toolbar does with [track]: draws, selects or erases. */
    fun commitTrack(track: PenTrack) {
        val previousEndTime = lastStrokeEndTime
        lastStrokeEndTime = track.endTime

        when (toolbarState.mode) {
            Mode.Erase -> eraseAlong(track)
            // On the main thread, as drawing is: selecting draws into the page's screen bitmap.
            Mode.Select -> commitUnderLock("Selection", track) { select(track) }
            Mode.Line -> commitUnderLock("Line", track) { drawLine(track) }
            Mode.Draw -> commitUnderLock("Stroke", track) { drawOrEraseByScribble(track, previousEndTime) }
        }
    }

    /** Erases along [track] with the chosen eraser, whatever the tool in the toolbar is. */
    fun eraseAlong(track: PenTrack) {
        if (!takesInput(track.showing)) {
            // Made on a page no longer shown, or not loaded yet: only the eraser track is cleared.
            log.i("Erasing dropped, its page is not shown any more or not loaded")
            rawDrawing.commitErase(track.inkArea.toScreenArea(), byPen = true)
            return
        }
        val erased = handleErase(page, history, pathOnPage(track), eraser = toolbarState.eraser)

        // Single atomic commit of the whole touched region: the native eraser indicator
        // track spans inkArea, the erased strokes' bounds are in erased, so repainting
        // their union both wipes the indicator and shows the erased result in one pass.
        // commitErase blocks input, draws synchronously, then drops the firmware overlay so
        // indicator + strokes disappear together (no double refresh, no gap to draw into).
        rawDrawing.commitErase(inkAreaWith(track, erased).toScreenArea(), byPen = true)
    }

    /**
     * Runs [commit] on the main thread under the drawing lock, if the page of [track] is still the one
     * up and loaded by then. Otherwise [track] is dropped and only its live ink is cleared.
     */
    private fun commitUnderLock(what: String, track: PenTrack, commit: () -> Unit) {
        val startTime = System.currentTimeMillis()
        coroutineScope.launch(Dispatchers.Main.immediate) {
            val admitted = CanvasEventBus.drawingInProgress.withLock {
                log.d("lock obtained in ${System.currentTimeMillis() - startTime} ms")
                takesInput(track.showing).also { if (it) commit() }
            }
            if (!admitted) {
                log.i("$what dropped, its page is not shown any more or not loaded")
                drawCanvas.refreshUi(track.inkArea)
            }
        }
    }

    private fun select(track: PenTrack) {
        handleSelect(
            page = page,
            selection = drawCanvas.selection,
            lassoMode = toolbarState.lassoMode,
            points = pathOnPage(track)
        )
        drawCanvas.refreshUi(track.inkArea)
    }

    private fun drawLine(track: PenTrack) {
        val viewport = page.viewport.value
        val [start, end] = lineEnds(track.points)
        val drawn = draw(transformToLine(viewport.toPage(start), viewport.toPage(end)))
        // On screen: the firmware's freehand track and the straight line drawn.
        drawCanvas.refreshUi(inkAreaWith(track, drawn))
    }

    /** Draws a stroke, or erases what is under it if it is a scribble. */
    private fun drawOrEraseByScribble(track: PenTrack, previousEndTime: Long) {
        val viewport = page.viewport.value
        val points = track.points.map(viewport::toPage)
        val erased = handleScribbleToErase(
            page,
            points,
            history,
            toolbarState.pen,
            toolbarState.activePenSetting.strokeSize,
            toolbarState.activePenSetting.color,
            previousEndTime,
            track.startTime
        )
        if (erased == null || erased.isEmpty) {
            log.d("Drawing...")
            rawDrawing.strokeDrawn(inkAreaWith(track, draw(points)).toScreenArea())
        } else {
            log.d("Erased by scribble, $erased")
            // Union the scribble track (firmware screen coords) with the erased
            // strokes' bounds so commitErase overwrites both in one pass while
            // still frozen. Scribble is not drawn into the page bitmap — we only
            // need the region to cover the firmware's live track.
            rawDrawing.commitErase(inkAreaWith(track, erased).toScreenArea(), byPen = true)
        }
    }

    /** Draws a stroke of the current pen through [points] of the page. Returns where, on the screen. */
    private fun draw(points: List<StrokePoint>): Rect? = handleDraw(
        page,
        page.currentPageId,
        history,
        toolbarState.activePenSetting.strokeSize,
        toolbarState.activePenSetting.color,
        toolbarState.pen,
        points
    )

    private fun pathOnPage(track: PenTrack): List<SimplePointF> {
        val viewport = page.viewport.value
        return track.points.map { point -> viewport.toPage(Offset(point.x, point.y)).let { SimplePointF(it.x, it.y) } }
    }

    /** The live ink of [track] and what it [changed] on the screen. */
    private fun inkAreaWith(track: PenTrack, changed: Rect?) =
        Rect(track.inkArea).apply { changed?.let { union(it) } }
}
