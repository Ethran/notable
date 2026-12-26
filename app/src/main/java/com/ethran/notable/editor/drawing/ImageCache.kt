package com.ethran.notable.editor.drawing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.core.util.lruCache
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.imageAddress
import com.ethran.notable.io.uriToBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Bitmaps are outside the heap; its limit only tells how much memory the device has to spare.
// On a Note Air 4C this is 64 MiB, about three photos that fill the screen.
private val MAX_BYTES = (Runtime.getRuntime().maxMemory() / 8).toInt()

private const val BYTES_PER_PIXEL = 4

/**
 * The bitmaps of a view's images, kept between draws as long as there is memory for them. A bitmap
 * has as many pixels as it is shown with, or fewer if its file has no more. Can be used from any thread.
 *
 * @property maxBytes How much memory the bitmaps may take together.
 */
internal class ImageCache(private val context: Context, private val maxBytes: Int = MAX_BYTES) {

    /** @property isBest Whether [bitmap] can't be sharper: it has all the pixels of its file, or all that fit in memory. */
    private class Decoded(val bitmap: Bitmap, val isBest: Boolean) {
        val bytes = bitmap.allocationByteCount
    }

    // By the image's file, so that it keeps its bitmap when it is moved, resized or pasted. Once
    // this is full, those not drawn for the longest time are dropped.
    private val kept = lruCache<String, Decoded>(maxBytes, sizeOf = { _, decoded -> decoded.bytes })

    /** The bitmap to draw [image] with at [zoom], read from its file if needed; null if that fails. */
    fun bitmapOf(image: Image, zoom: Float): Bitmap? =
        (keptFor(image, zoom) ?: decode(image, zoom)?.also { keep(image, it) })?.bitmap

    /**
     * Reads [images] in the background, as many as fit in memory together, so that drawing them at
     * [zoom] doesn't wait for their files. Those nearest to [areaInView] come first.
     */
    suspend fun decodeAhead(images: List<Image>, zoom: Float, areaInView: Rect) = withContext(Dispatchers.IO) {
        var free = maxBytes.toLong()
        images.sortedBy { abs(it.y + it.height / 2 - areaInView.centerY()) }
            .distinctBy { it.uri }
            // More would push each other out.
            .filter { image ->
                val bytes = keptFor(image, zoom)?.bytes?.toLong() ?: mostBytes(image, zoom)
                (bytes <= free).also { fits -> if (fits) free -= bytes }
            }
            .forEach { image ->
                ensureActive()
                val _ = bitmapOf(image, zoom)
            }
    }

    // A bitmap's size is rounded down, so it can be a pixel short.
    private fun keptFor(image: Image, zoom: Float): Decoded? = image.uri?.let { kept[it] }?.takeIf {
        it.isBest || it.bitmap.width + 1 >= image.width * zoom && it.bitmap.height + 1 >= image.height * zoom
    }

    private fun mostBytes(image: Image, zoom: Float): Long =
        (image.width * zoom * image.height * zoom * BYTES_PER_PIXEL).toLong().coerceAtMost(maxBytes.toLong())

    private fun keep(image: Image, decoded: Decoded) {
        if (decoded.bytes <= maxBytes) kept.put(image.uri, decoded)
    }

    private fun decode(image: Image, zoom: Float): Decoded? {
        val uri = image.uri ?: return null
        var isBest = false
        val bitmap = uriToBitmap(context, imageAddress(uri)) { size ->
            // As parts of the file's width and height.
            val shown = max(image.width * zoom / size.width, image.height * zoom / size.height)
            val most = min(1f, sqrt(maxBytes.toFloat() / BYTES_PER_PIXEL / size.width / size.height))
            isBest = shown >= most
            val scale = min(shown, most)
            setTargetSize((size.width * scale).toInt().coerceAtLeast(1), (size.height * scale).toInt().coerceAtLeast(1))
        }
        return bitmap?.let { Decoded(it, isBest) }
    }
}
