package com.ethran.notable.editor.drawing

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import com.ethran.notable.data.Ink
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.utils.DomainError

/**
 * Draws the ink of the pages a view shows, and keeps what takes long to make for it: the bitmaps of
 * images ([ImageCache]), and what slow pens drew ([StrokeRecorder]). That is freed with the view.
 */
internal class InkPainter(context: Context) {

    private val imageCache = ImageCache(context)
    private val strokeRecorder = StrokeRecorder(StrokeRenderers.current)

    /** Reads the images that are drawn together at [zoom], on another thread ([ImageCache.decodeAhead]). */
    suspend fun readImages(imagesInView: List<Image>, zoom: Float): Unit = imageCache.decodeAhead(imagesInView, zoom)

    /** Reads what fits of a page's other images, for when they come into view ([ImageCache.decodeOthers]). */
    suspend fun readOtherImages(pageImages: List<Image>, zoom: Float, areaInView: Rect): Unit =
        imageCache.decodeOthers(pageImages, zoom, areaInView)

    /** Whether a [draw] of [area] lacks pixels that [readImages] can get ([ImageCache.lacks]). */
    fun lacksImages(imagesInView: List<Image>, zoom: Float, area: Rect): Boolean =
        imageCache.lacks(imagesInView, zoom, area)

    /** Whether [image] has been read, so that [draw] shows it. */
    fun hasImage(image: Image): Boolean = imageCache.bitmapOf(image) != null

    /** Runs the slow pens of [strokes], on other threads ([StrokeRecorder.recordAhead]). */
    suspend fun recordStrokes(strokes: List<Stroke>, areaInView: Rect): Unit =
        strokeRecorder.recordAhead(strokes, areaInView)

    /**
     * [recordStrokes], and then makes [strokes] quicker to draw ([StrokeRecorder.recordAndMerge]). That takes
     * long, so it is for a page that is shown already.
     */
    suspend fun recordAndMergeStrokes(strokes: List<Stroke>, areaInView: Rect): Unit =
        strokeRecorder.recordAndMerge(strokes, areaInView)

    /** [drawInk] with what is kept. Images that aren't read yet are left out; slow pens that haven't run yet do so now. */
    @IgnorableReturnValue
    fun draw(canvas: Canvas, ink: Ink, scroll: Offset): DomainError? = drawInk(
        canvas,
        if (ink.images.none(imageCache::isPending)) ink
        else ink.copy(images = ink.images.filterNot(imageCache::isPending)),
        scroll,
        bitmapOf = imageCache::bitmapOf,
        drawStrokes = strokeRecorder::drawStrokes,
    )
}
