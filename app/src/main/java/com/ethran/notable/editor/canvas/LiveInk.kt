package com.ethran.notable.editor.canvas

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.createBitmap
import androidx.core.graphics.toRect
import androidx.core.graphics.withSave
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.drawing.StrokeRenderers
import com.ethran.notable.editor.drawing.inkBounds
import com.ethran.notable.editor.drawing.isTextured
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.createStroke
import com.ethran.notable.editor.utils.minus
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.DomainError
import com.ethran.notable.utils.map
import com.ethran.notable.utils.onFailure
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

private val log = ShipBook.getLogger("LiveInk")

// From posting the page until the screen shows it: a few frames.
private val PAGE_SHOWN_AFTER = 80.milliseconds

// Of all live ink. Beyond it, more of a stroke is drawn anew for each frame.
private const val MAX_PICTURE_BYTES = 32L * 1024 * 1024

/**
 * Shows the ink of [AndroidPen] over the page until the page itself shows it. Lies on top of [DrawCanvas],
 * whose surface is a hole in the window. Main thread.
 */
@SuppressLint("ViewConstructor")
class LiveInk(private val canvas: DrawCanvas, private val page: PageView, private val scope: CoroutineScope) :
    View(canvas.context) {
    private class FinishedStroke(val preview: StrokePreview, val area: Rect) {
        var posted = false
    }

    private var active: StrokePreview? = null

    // Finished, but maybe not visible on the page yet: their ink stays, or they would blink.
    private val finished = mutableListOf<FinishedStroke>()

    fun startStroke(preview: StrokePreview) {
        active = preview
    }

    /** Adds [points] of the screen to the stroke under way. */
    fun addPoints(points: List<StrokePoint>) {
        val used = finished.sumOf { it.preview.pictureBytes }
        active?.let { it.addPoints(points, room = MAX_PICTURE_BYTES - used - it.pictureBytes) }
        postInvalidateOnAnimation()
    }

    /** The stroke under way is finished. Its ink, in [area] of the screen, stays until [pagePosted] with all of it. */
    fun finishStroke(area: Rect) {
        active?.let { finished += FinishedStroke(it, area) }
        active = null
    }

    /** Takes the stroke under way off the screen. */
    fun cancelStroke() {
        if (active == null) return
        active = null
        postInvalidateOnAnimation()
    }

    /** [area] of the page (null: all of it) was posted: the strokes in it can lose their live ink. */
    fun pagePosted(area: Rect?) {
        if (finished.removeAll { !it.preview.target.isShownBy(page) }) postInvalidateOnAnimation()
        val shown = finished.filter { !it.posted && (area == null || area.contains(it.area)) }
        if (shown.isEmpty()) return
        shown.forEach { it.posted = true }
        scope.launch {
            delay(PAGE_SHOWN_AFTER)
            if (finished.removeAll(shown)) postInvalidateOnAnimation()
        }
    }

    /** Takes all live ink away: the surface is going. */
    fun clear() {
        active = null
        finished.clear()
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        for (ink in finished) if (ink.preview.target.isShownBy(page)) ink.preview.draw(canvas)
        active?.let { if (it.target.isShownBy(page)) it.draw(canvas) }
    }
}

/** What a pen stroke is written on, as it was when the pen went down. It may be written in [writingArea] of the screen. */
class StrokeTarget(val pageId: String, val showing: Long, val viewport: PageViewport, val writingArea: Rect) {
    /** [page] still shows this, in the same place. */
    fun isShownBy(page: PageView) = showing == page.currentShowing && viewport == page.viewport.value
}

/** How a [StrokePreview] looks. [alpha] below 255 lets the page show through. */
class PreviewStyle(val pen: Pen, val size: Float, val color: Int, val alpha: Int = 255)

/**
 * A stroke that is being written, drawn with the renderer of saved ink. Only its end is drawn anew for each
 * frame: what is before is kept in small pictures, so a long stroke takes no longer than a short one.
 */
class StrokePreview(
    private val style: PreviewStyle,
    val target: StrokeTarget,
) {
    private val viewport get() = target.viewport

    private class Piece(val picture: Bitmap, val left: Float, val top: Float)

    private val pieces = mutableListOf<Piece>()
    var pictureBytes = 0L
        private set

    // The points of the page that aren't in [pieces], after [alreadyDrawn] that are.
    private val pendingPoints = ArrayList<StrokePoint>()
    private var alreadyDrawn = 0
    private var pendingStroke: Stroke? = null // of [pendingPoints], until that changes
    private var bytesNeeded = 0L // at least; a next picture that didn't fit isn't tried again with less room

    // The grains of a texture would be denser where pieces overlap.
    private val overlap = if (style.pen.isTextured) 0 else OVERLAP_POINTS

    /** Adds [added] points of the screen. New pictures take [room] bytes at most. */
    fun addPoints(added: List<StrokePoint>, room: Long) {
        added.mapTo(pendingPoints, viewport::toPage)
        pendingStroke = null
        val budget = pictureBytes + room
        while (pendingPoints.size - alreadyDrawn > PIECE_POINTS + END_POINTS && bytesNeeded <= budget - pictureBytes) {
            val last = alreadyDrawn + PIECE_POINTS
            if (!cachePiece(stroke(pendingPoints.subList(0, last + 1)), budget - pictureBytes)) return
            pendingPoints.subList(0, last - overlap).clear()
            alreadyDrawn = overlap
        }
    }

    /** Keeps [part] as a picture. Returns false if that takes more than [room], or fails. */
    private fun cachePiece(part: Stroke, room: Long): Boolean {
        val area = screenArea(part)
        if (!area.intersect(target.writingArea)) return true // nothing to see of it
        bytesNeeded = 4L * area.width() * area.height()
        if (bytesNeeded > room) return false
        val picture = drawPicture(part, area).onFailure {
            bytesNeeded = Long.MAX_VALUE // no more pictures of this stroke
            return false
        }
        bytesNeeded = 0
        pieces += Piece(picture, area.left.toFloat(), area.top.toFloat())
        pictureBytes += picture.allocationByteCount
        return true
    }

    /** Whole pixels around the ink of [part], so at least one each way. */
    private fun screenArea(part: Stroke): Rect {
        val ink = RectF(inkBounds(part)) - viewport.scroll
        return RectF(ink.left * viewport.zoom, ink.top * viewport.zoom, ink.right * viewport.zoom, ink.bottom * viewport.zoom).toRect()
    }

    private fun drawPicture(part: Stroke, area: Rect): AppResult<Bitmap, DomainError> = try {
        val picture = createBitmap(area.width(), area.height())
        val canvas = Canvas(picture)
        canvas.translate(-area.left.toFloat(), -area.top.toFloat())
        drawOn(canvas, part).map { picture }
    } catch (e: OutOfMemoryError) {
        log.e("No memory for a picture of live ink", e)
        AppResult.Error(DomainError.DrawingError("No memory for live ink"))
    }

    fun draw(canvas: Canvas) {
        if (pendingPoints.size < 2) return // not a line yet: the fountain pen takes it for an error
        canvas.withSave {
            val _ = clipRect(target.writingArea)
            // As one layer, or see-through ink would be darker where the pieces meet.
            if (style.alpha < 255) { val _ = saveLayerAlpha(null, style.alpha) }
            for (piece in pieces) drawBitmap(piece.picture, piece.left, piece.top, null)
            drawOn(this, pendingStroke ?: stroke(pendingPoints).also { pendingStroke = it })
        }
    }

    private fun stroke(points: List<StrokePoint>) = createStroke(target.pageId, points, style.size, style.color, style.pen)

    @IgnorableReturnValue // the renderer logs a failure
    private fun drawOn(canvas: Canvas, stroke: Stroke): AppResult<Unit, DomainError> {
        val saved = canvas.save()
        canvas.scale(viewport.zoom, viewport.zoom)
        canvas.translate(-viewport.scroll.x, -viewport.scroll.y)
        return StrokeRenderers.current.drawStroke(canvas, stroke, Offset.Zero).also { canvas.restoreToCount(saved) }
    }

    private companion object {
        /** Points in one picture. */
        const val PIECE_POINTS = 48

        /** The pens smooth, so the last points still move as more come. */
        const val END_POINTS = 16

        /** Points drawn again with the next piece, as the pens start and end a stroke differently. */
        const val OVERLAP_POINTS = 8
    }
}
