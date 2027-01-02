package com.ethran.notable.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import androidx.annotation.MainThread
import androidx.compose.ui.unit.IntOffset
import androidx.core.graphics.createBitmap
import androidx.core.graphics.toRectF
import androidx.core.graphics.transform
import com.ethran.notable.data.BackgroundFrame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

private const val OVERLAP = 2

/**
 * The bitmaps behind what a view shows on the screen: that of its page ([bitmap]), a spare one, and during a zoom the
 * page as drawn last ([ZoomPreview]). It knows areas of the screen, not what is on the page: its [PageView] draws that
 * into [canvas]. Changed on the main thread only.
 *
 * @param viewport where the view is now.
 */
internal class ScreenBuffers(width: Int, height: Int, private val viewport: StateFlow<PageViewport>) {
    /** The page drawn at [bitmapViewport]. */
    @Volatile
    var bitmap = createBitmap(width, height)
        private set

    /** Draws into [bitmap], in page pixels. */
    @Volatile
    var canvas = Canvas(bitmap)
        private set

    /** The background [bitmap] was drawn with, to show it again from the shelf. Null if it has to be drawn anew then. */
    @Volatile
    var background: BackgroundFrame? = null

    // Spare screen-sized buffer reused by scrolls and transform previews to avoid
    // allocating a new bitmap on every step. Ping-ponged with [bitmap]; recreated
    // when its size or config no longer matches, and dropped on a page switch.
    private var spare: Bitmap? = null

    private val zoomPreviewFlow = MutableStateFlow<ZoomPreview?>(null)

    /** What the screen shows during a zoom, and null at any other time. */
    var zoomPreview by zoomPreviewFlow::value
        private set

    /** The viewport [bitmap] shows: during a zoom it stays as it was before. */
    val bitmapViewport: PageViewport get() = zoomPreview?.start ?: viewport.value

    /** [bitmapViewport], as it changes. */
    val bitmapViewports: Flow<PageViewport> =
        combine(viewport, zoomPreviewFlow) { viewport, preview -> preview?.start ?: viewport }

    /** Another page or a new size takes the screen: [bitmap], at [zoom]. Drops what was made for the one before. */
    @MainThread
    fun show(bitmap: Bitmap, zoom: Float, background: BackgroundFrame?) {
        this.background = background
        this.bitmap = bitmap
        canvas = Canvas(bitmap).apply { scale(zoom, zoom) }
        spare = null
        zoomPreview = null
    }

    /** Puts in an empty bitmap, to draw the whole page anew at [zoom]. */
    @MainThread
    fun clear(zoom: Float) {
        val empty = createBitmap(canvas.width, canvas.height, bitmap.config!!)
//        bitmap.recycle() -- It causes race condition with init from persistent layer
        swapIn(empty, zoom)
    }

    private fun swapIn(next: Bitmap, zoom: Float) {
        bitmap = next
        canvas.setBitmap(next)
        canvas.scale(zoom, zoom)
    }

    /** A bitmap like [bitmap] to draw into: the spare one if it fits, or else a new one. */
    @MainThread
    fun takeSpare(): Bitmap {
        val current = bitmap
        val fitting = spare?.takeIf {
            it.width == current.width && it.height == current.height && it.config == current.config
        }
        spare = null
        return fitting ?: createBitmap(current.width, current.height, current.config!!)
    }

    /* ---------------- scrolling ---------------- */

    /** Moves the page on [bitmap] by [movement], at [zoom], and has each area that exposes drawn with [draw]. */
    @MainThread
    fun shiftBy(movement: IntOffset, zoom: Float, draw: (exposed: Rect) -> Unit) {
        val previous = bitmap
        // Shift the existing bitmap content into the spare buffer, reusing it across scroll events.
        val shifted = takeSpare()
        Canvas(shifted).drawBitmap(previous, -movement.x.toFloat(), -movement.y.toFloat(), null)

        // Swap in the shifted bitmap; the old live buffer becomes the next spare.
        spare = previous
        swapIn(shifted, zoom)

        val width = previous.width
        val height = previous.height
        drawOutside(alreadyDrawnRectAfterShift(movement, width, height), width, height, zoom, draw)
    }

    private fun alreadyDrawnRectAfterShift(movement: IntOffset, screenW: Int, screenH: Int): Rect {
        val dx = -movement.x
        val dy = -movement.y
        val left = max(0, dx)
        val top = max(0, dy)
        val right = min(screenW, dx + screenW)
        val bottom = min(screenH, dy + screenH)
        return Rect(left, top, right, bottom)
    }

    /** Draws the bands of the screen around [dstRect], each a little over its edge. */
    private fun drawOutside(dstRect: Rect, screenW: Int, screenH: Int, zoom: Float, draw: (Rect) -> Unit) {
        val scaledOverlap = ceil(OVERLAP * zoom.coerceAtLeast(1f)).toInt()

        // Uncovered top band
        if (dstRect.top > 0) {
            val r = Rect(
                0,
                0,
                screenW,
                (dstRect.top + scaledOverlap).coerceAtMost(screenH)
            )
            if (!r.isEmpty) draw(r)
        }
        // Uncovered bottom band
        if (dstRect.bottom < screenH) {
            val r = Rect(
                0, (dstRect.bottom - scaledOverlap).coerceAtLeast(0), screenW, screenH
            )
            if (!r.isEmpty) draw(r)
        }
        // Uncovered left band
        if (dstRect.left > 0) {
            val r = Rect(
                0,
                (dstRect.top - scaledOverlap).coerceAtLeast(0),
                (dstRect.left + scaledOverlap).coerceAtMost(screenW),
                (dstRect.bottom + scaledOverlap).coerceAtMost(screenH)
            )
            if (!r.isEmpty) draw(r)
        }
        // Uncovered right band
        if (dstRect.right < screenW) {
            val r = Rect(
                (dstRect.right - scaledOverlap).coerceAtLeast(0),
                (dstRect.top - scaledOverlap).coerceAtLeast(0),
                screenW,
                (dstRect.bottom + scaledOverlap).coerceAtMost(screenH)
            )
            if (!r.isEmpty) draw(r)
        }
    }

    /* ---------------- zooming ---------------- */

    /**
     * What the screen shows during a zoom ([drawScreen]): [bitmap], the page as drawn last, at [viewport]. Belongs to
     * the shown page: a page change drops it. [requestedZoom] is the view's own zoom when that draw began, and [start]
     * the viewport before the zoom.
     */
    class ZoomPreview(
        val bitmap: Bitmap, val viewport: PageViewport, val requestedZoom: Float, val start: PageViewport,
    )

    /** From now on the screen shows [bitmap], drawn at [start], scaled to where the view is. */
    @MainThread
    fun startZoom(start: PageViewport) {
        zoomPreview = ZoomPreview(bitmap, start, start.zoom, start)
    }

    /** From now on the screen shows [drawn], the page drawn at [at] during the zoom ([ZoomPreview]). Returns that. */
    @MainThread
    fun showPreview(drawn: Bitmap, at: PageViewport, requestedZoom: Float): ZoomPreview {
        val previous = checkNotNull(zoomPreview) { "no zoom has begun" }
        if (previous.bitmap !== bitmap) spare = previous.bitmap
        return ZoomPreview(drawn, at, requestedZoom, previous.start).also { zoomPreview = it }
    }

    /** The page in focus is another one, which shows at [onNewPage] of a viewport of the one before. Nothing moves. */
    @MainThread
    fun changeFocus(onNewPage: (PageViewport) -> PageViewport) {
        zoomPreview = zoomPreview?.run { ZoomPreview(bitmap, onNewPage(viewport), requestedZoom, onNewPage(start)) }
    }

    /** The screen shows [bitmap] again. */
    @MainThread
    fun endZoom() {
        // The preview is no longer shown: its bitmap is the next spare buffer.
        zoomPreview?.let { if (spare == null) spare = it.bitmap }
        zoomPreview = null
    }

    /**
     * Draws what the screen shows in [area]: the page's bitmap, or during a zoom the page as drawn last, scaled and
     * moved to where the viewport shows it, on white where it doesn't reach.
     */
    @MainThread
    fun drawScreen(canvas: Canvas, area: Rect) {
        val preview = zoomPreview ?: return canvas.drawBitmap(bitmap, area, area, null)
        val toScreen = preview.viewport.screenTransformTo(viewport.value)
        val reached = Rect(0, 0, preview.bitmap.width, preview.bitmap.height).toRectF().transform(toScreen)
        if (!reached.contains(area.toRectF())) canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(preview.bitmap, toScreen, null)
    }

    /**
     * Differs whenever [drawScreen] draws something else: a bitmap gets a new generation id with every change, and no
     * two have the same.
     */
    val key: Any
        @MainThread get() = zoomPreview?.let { it.bitmap.generationId to viewport.value } ?: bitmap.generationId
}
