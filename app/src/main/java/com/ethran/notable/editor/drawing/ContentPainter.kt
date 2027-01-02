package com.ethran.notable.editor.drawing

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.utils.DomainError
import io.shipbook.shipbooksdk.ShipBook

/**
 * Draws strokes and images for a view, and keeps what takes long to make: the bitmaps of images
 * ([ImageCache]), and what slow pens drew ([StrokeRecorder]). That is freed with the view.
 */
internal class ContentPainter(context: Context) {
    private val log = ShipBook.getLogger("ContentPainter")

    private val imageCache = ImageCache(context)
    private val strokeRecorder = StrokeRecorder(StrokeRenderers.current)

    /** Reads the images that are drawn together at [zoom], on another thread ([ImageCache.decodeAhead]). */
    suspend fun readImages(imagesInView: List<Image>, zoom: Float) = imageCache.decodeAhead(imagesInView, zoom)

    /** Reads what fits of a page's other images, for when they come into view ([ImageCache.decodeOthers]). */
    suspend fun readOtherImages(pageImages: List<Image>, zoom: Float, areaInView: Rect) =
        imageCache.decodeOthers(pageImages, zoom, areaInView)

    /** Whether a [draw] of [area] lacks pixels that [readImages] can get ([ImageCache.lacks]). */
    fun lacksImages(imagesInView: List<Image>, zoom: Float, area: Rect): Boolean =
        imageCache.lacks(imagesInView, zoom, area)

    /** Whether [image] has been read, so that [draw] shows it. */
    fun hasImage(image: Image): Boolean = imageCache.bitmapOf(image) != null

    /**
     * Runs the slow pens of the strokes of [pages], each with the area in view in the coordinates of its page, on
     * other threads ([StrokeRecorder.recordAhead]).
     */
    suspend fun recordStrokes(pages: List<Pair<List<Stroke>, Rect>>) = strokeRecorder.recordAhead(pages)

    /** Whether the slow pens of [strokes] have run, so that drawing them is quick. */
    fun isRecorded(strokes: List<Stroke>): Boolean = strokeRecorder.isRecorded(strokes)

    /**
     * [recordStrokes], and then makes them quicker to draw ([StrokeRecorder.recordAndMerge]). That takes long, so it is
     * for pages that are shown already.
     */
    suspend fun recordAndMergeStrokes(pages: List<Pair<List<Stroke>, Rect>>) = strokeRecorder.recordAndMerge(pages)

    /**
     * Runs the slow pens of [strokes] that haven't run yet: before a [draw], once for all pages drawn together
     * ([StrokeRecorder.recordMissing]).
     */
    fun recordMissing(strokes: List<Stroke>) = strokeRecorder.recordMissing(strokes)

    /** [drawContent] with what is kept. Images that aren't read yet are left out. Never throws: it logs and returns what went wrong. */
    @IgnorableReturnValue
    fun draw(canvas: Canvas, content: PageContent, scroll: Offset): DomainError? = try {
        // Looked up once: on another thread than the main one, the cache can drop a bitmap during the draw.
        val bitmaps = content.images.associate { it.id to imageCache.bitmapOf(it) }
        val ready = content.copy(images = content.images.filter { bitmaps[it.id] != null || imageCache.isUnreadable(it) })
        drawContent(canvas, ready, scroll, { bitmaps[it.id] }, strokeRecorder::drawStrokes)
    } catch (e: Exception) {
        log.e("Drawing strokes and images failed", e)
        DomainError.DrawingError("Strokes and images failed: ${e.message ?: e}")
    }
}
