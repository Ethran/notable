package com.ethran.notable.editor.drawing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Size
import androidx.core.util.lruCache
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.imageAddress
import com.ethran.notable.io.uriToBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.min
import kotlin.math.sqrt

// Bitmaps are outside the heap; its limit only tells how much memory the device has to spare.
// On a Note Air 4C this is 64 MiB, about three photos that fill the screen.
private val MAX_BYTES = (Runtime.getRuntime().maxMemory() / 8).toInt()

// Not RGB_565, which takes half: its greys have a tint that colour e-ink shows (#465).
private const val BYTES_PER_PIXEL = 4

/**
 * The bitmaps of a view's images, kept between draws as long as there is memory for them. A bitmap
 * has as many pixels as it is shown with, or fewer if its file has no more. Can be used from any thread.
 *
 * @property maxBytes How much memory the bitmaps may take together.
 */
internal class ImageCache(private val context: Context, private val maxBytes: Int = MAX_BYTES) {

    /** @property fileSize How large the image is in its file. [bitmap] can have fewer pixels. */
    private class Decoded(val bitmap: Bitmap, val fileSize: Size) {
        val bytes = bitmap.allocationByteCount
        val pixels = bitmap.width * bitmap.height
    }

    // By the image's file, so that it keeps its bitmap when it is moved, resized or pasted. Once
    // this is full, those not drawn for the longest time are dropped.
    private val kept = lruCache<String, Decoded>(maxBytes, sizeOf = { _, decoded -> decoded.bytes })

    /** The bitmap to draw [image] with at [zoom], read from its file if needed; null if that fails. */
    fun bitmapOf(image: Image, zoom: Float): Bitmap? =
        (keptFor(image, zoom) ?: decode(image, zoom)?.let { keep(image, it) })?.bitmap

    /**
     * The zoom to read [imagesInView] at when they are shown at [zoom]: less if they need more memory
     * than there is. Read at [zoom], they would push each other out, and each draw would read them again.
     */
    fun zoomThatFits(imagesInView: List<Image>, zoom: Float): Float {
        val needed = largestCopies(imagesInView).sumOf { bytesAt(it, zoom) }
        return if (needed <= maxBytes) zoom else zoom * sqrt(maxBytes / needed.toFloat())
    }

    /**
     * Reads [images] in the background, as many as fit in memory together, so that drawing them at
     * [zoom] doesn't wait for their files. Those in [areaInView] come first, then the nearest.
     */
    suspend fun decodeAhead(images: List<Image>, zoom: Float, areaInView: Rect) = withContext(Dispatchers.IO) {
        val (inView, others) = images.partition { it.distanceTo(areaInView) < 0 }
        val zoomToRead = zoomThatFits(inView, zoom)
        var free = maxBytes.toLong()
        fun read(image: Image) {
            ensureActive()
            val decoded = keptFor(image, zoomToRead) ?: decode(image, zoomToRead)?.let {
                // The view may have left the page meanwhile, and needs the memory for another one.
                ensureActive()
                keep(image, it)
            }
            free -= decoded?.bytes ?: 0
        }
        largestCopies(inView).forEach(::read)
        // More than fits would push out those in view.
        largestCopies(others.sortedBy { it.distanceTo(areaInView) }).forEach { image ->
            if (bytesAt(image, zoomToRead).coerceAtMost(maxBytes.toLong()) <= free) read(image)
        }
    }

    /** The largest copy of each image: one bitmap serves them all. */
    private fun largestCopies(images: List<Image>): List<Image> =
        images.groupBy { it.uri }.values.map { copies -> copies.maxBy { it.width * it.height } }

    /** How far this image is from [area], sideways or up and down; negative if part of it is inside. */
    private fun Image.distanceTo(area: Rect): Int =
        maxOf(x - area.right, area.left - (x + width), y - area.bottom, area.top - (y + height))

    /** How much memory [image] takes with a pixel for each one it is shown on at [zoom]. Its file may have fewer. */
    private fun bytesAt(image: Image, zoom: Float): Long =
        (image.width * zoom * image.height * zoom * BYTES_PER_PIXEL).toLong()

    /**
     * How large to read [image] to show it at [zoom]: with a pixel for each one it is shown on, but no
     * more than its file has on that side, or than fit in memory. So it never takes more than [bytesAt].
     */
    private fun sizeToRead(image: Image, zoom: Float, fileSize: Size): Size {
        val width = min(image.width * zoom, fileSize.width.toFloat())
        val height = min(image.height * zoom, fileSize.height.toFloat())
        val scale = min(1f, sqrt(maxBytes / (width * height * BYTES_PER_PIXEL)))
        return Size((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
    }

    // Only the number of pixels counts, not the sides, so that copies stretched in different ways
    // never read the file again in turn.
    private fun keptFor(image: Image, zoom: Float): Decoded? = image.uri?.let { kept[it] }?.takeIf {
        val needed = sizeToRead(image, zoom, it.fileSize)
        it.pixels >= needed.width * needed.height
    }

    /** Keeps [decoded], unless another thread has read [image] sharper meanwhile. Returns the sharper one. */
    private fun keep(image: Image, decoded: Decoded): Decoded = synchronized(kept) {
        kept[image.uri]?.takeIf { it.pixels > decoded.pixels }
            ?: decoded.also { if (it.bytes <= maxBytes) kept.put(image.uri, it) }
    }

    private fun decode(image: Image, zoom: Float): Decoded? {
        val uri = image.uri ?: return null
        var fileSize = Size(1, 1)
        val bitmap = uriToBitmap(context, imageAddress(uri)) { size ->
            fileSize = size
            val target = sizeToRead(image, zoom, size)
            setTargetSize(target.width, target.height)
        }
        // A file with more than 8 bits a colour gives twice as many bytes, which a page can't show.
        val drawn = if (bitmap?.config == Bitmap.Config.ARGB_8888) bitmap else bitmap?.copy(Bitmap.Config.ARGB_8888, false)
        return drawn?.let { Decoded(it, fileSize) }
    }
}
