package com.ethran.notable.editor.canvas

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.View
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.createBitmap
import androidx.core.graphics.toRect
import androidx.core.graphics.withSave
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.drawing.OnyxStrokeStyle
import com.ethran.notable.editor.drawing.StrokeRenderers
import com.ethran.notable.editor.drawing.StrokeStyleRegistry
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.calculateBoundingBox
import com.ethran.notable.editor.utils.createStroke
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

// From posting the page until the screen shows it: a few frames.
private val PAGE_SHOWN_AFTER = 80.milliseconds

/**
 * Shows the ink of [AndroidPen] over the page until the page itself shows it. Lies on top of [DrawCanvas],
 * whose surface is a hole in the window. Main thread.
 */
@SuppressLint("ViewConstructor")
class LiveInk(private val canvas: DrawCanvas, private val page: PageView, private val scope: CoroutineScope) :
    View(canvas.context) {
    private var active: LiveStroke? = null

    // Finished, but maybe not visible on the page yet: their ink stays, or they would blink.
    private val lifted = mutableListOf<LiveStroke>()

    fun start(stroke: LiveStroke) {
        active = stroke
    }

    /** Adds [points] of the screen to the stroke under way. */
    fun add(points: List<StrokePoint>) {
        active?.add(points)
        postInvalidateOnAnimation()
    }

    /** The stroke under way is finished. Its ink stays until [pagePosted]. */
    fun lift() {
        active?.let { lifted += it }
        active = null
    }

    /** Takes the stroke under way off the screen. */
    fun cancel() {
        if (active == null) return
        active = null
        postInvalidateOnAnimation()
    }

    /** [area] of the page (null: all of it) was posted: the strokes in it can lose their live ink. */
    fun pagePosted(area: Rect?) {
        if (lifted.removeAll { !it.isOn(page) }) postInvalidateOnAnimation()
        val shown = lifted.filter { !it.posted && (area == null || area.contains(it.bounds)) }
        if (shown.isEmpty()) return
        shown.forEach { it.posted = true }
        scope.launch {
            delay(PAGE_SHOWN_AFTER)
            if (lifted.removeAll(shown)) postInvalidateOnAnimation()
        }
    }

    /** Takes all live ink away: the surface is going. */
    fun clear() {
        active = null
        lifted.clear()
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        for (stroke in lifted) if (stroke.isOn(page)) stroke.draw(canvas)
        active?.let { if (it.isOn(page)) it.draw(canvas) }
    }
}

/** How a live stroke looks. [alpha] below 255 lets the page show through. */
class LiveLook(val pen: Pen, val size: Float, val color: Int, val alpha: Int = 255)

/**
 * A stroke that is being written, drawn with the renderer of saved ink. Only its end is drawn anew for each
 * frame: what is before is kept in small pictures, so a long stroke takes no longer than a short one.
 */
class LiveStroke(
    private val look: LiveLook,
    private val pageId: String,
    val showing: Long,
    private val viewport: PageViewport,
    val limit: Rect,
) {
    private class Piece(val picture: Bitmap, val left: Float, val top: Float)

    private val points = ArrayList<StrokePoint>() // of the page
    private val pieces = mutableListOf<Piece>()
    private var kept = 0 // points up to this one are in [pieces]

    // The grains of a texture would be denser where pieces overlap.
    private val overlap = if (StrokeStyleRegistry.forPen(look.pen)?.onyx is OnyxStrokeStyle.Textured) 0 else OVERLAP

    /** Around its points on the screen. */
    val bounds = Rect()
    var posted = false

    /** [page] still shows what this was written on, in the same place. */
    fun isOn(page: PageView) = showing == page.currentShowing && viewport == page.viewport.value

    fun add(added: List<StrokePoint>) {
        if (added.isEmpty()) return
        val area = calculateBoundingBox(added) { Pair(it.x, it.y) }.toRect()
        if (points.isEmpty()) bounds.set(area) else bounds.union(area)
        added.mapTo(points, viewport::toPage)
        while (points.size - kept > PIECE + END) {
            keep(points.subList((kept - overlap).coerceAtLeast(0), kept + PIECE + 1))
            kept += PIECE
        }
    }

    private fun keep(part: List<StrokePoint>) {
        val onScreen = calculateBoundingBox(part) { Pair(it.x, it.y) }
        val reach = look.size + EXTRA_REACH
        onScreen.inset(-reach, -reach)
        onScreen.offset(-viewport.scroll.x, -viewport.scroll.y)
        val area = Rect(
            (onScreen.left * viewport.zoom).toInt() - 1, (onScreen.top * viewport.zoom).toInt() - 1,
            (onScreen.right * viewport.zoom).toInt() + 1, (onScreen.bottom * viewport.zoom).toInt() + 1,
        )
        if (!area.intersect(limit)) return
        val picture = createBitmap(area.width(), area.height())
        val canvas = Canvas(picture)
        canvas.translate(-area.left.toFloat(), -area.top.toFloat())
        drawPart(canvas, part)
        pieces += Piece(picture, area.left.toFloat(), area.top.toFloat())
    }

    fun draw(canvas: Canvas) {
        if (points.isEmpty()) return
        canvas.withSave {
            val _ = clipRect(limit)
            // As one layer, or see-through ink would be darker where the pieces meet.
            if (look.alpha < 255) { val _ = saveLayerAlpha(null, look.alpha) }
            for (piece in pieces) drawBitmap(piece.picture, piece.left, piece.top, null)
            drawPart(this, points.subList((kept - overlap).coerceAtLeast(0), points.size))
        }
    }

    private fun drawPart(canvas: Canvas, part: List<StrokePoint>) = canvas.withSave {
        scale(viewport.zoom, viewport.zoom)
        translate(-viewport.scroll.x, -viewport.scroll.y)
        StrokeRenderers.current.drawStroke(this, createStroke(pageId, part, look.size, look.color, look.pen), Offset.Zero)
    }

    private companion object {
        /** Points in one picture. */
        const val PIECE = 48

        /** The pens smooth, so the last points still move as more come. */
        const val END = 16

        /** Points drawn again with the next piece, as the pens start and end a stroke differently. */
        const val OVERLAP = 8

        /** How far ink reaches beyond the size of its pen, in px of the page. */
        const val EXTRA_REACH = 20f
    }
}
