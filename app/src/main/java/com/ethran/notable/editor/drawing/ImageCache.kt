package com.ethran.notable.editor.drawing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Size
import androidx.core.util.lruCache
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.imageAddress
import com.ethran.notable.io.uriToBitmap
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min
import kotlin.math.sqrt

// Bitmaps are outside the heap; its limit only tells how much memory the device has to spare.
// On a Note Air 4C this is 64 MiB, about three photos that fill the screen.
private val MAX_BYTES = (Runtime.getRuntime().maxMemory() / 8).toInt()

// Not RGB_565, which takes half: its greys have a tint that colour e-ink shows (#465).
private const val BYTES_PER_PIXEL = 4

/**
 * The bitmaps of a view's images, kept between draws as long as there is memory for them. A bitmap
 * has as many pixels as it is shown with, or fewer if its file has no more.
 *
 * Images are drawn with the bitmaps there are ([bitmapOf]): on the main thread, or during a zoom on another.
 * [decodeAhead] reads the files before. What a draw [lacks] all the same is read after it, for another draw.
 *
 * @property maxBytes How much memory the bitmaps may take together.
 */
internal class ImageCache(private val context: Context, private val maxBytes: Int = MAX_BYTES) {
    private val log = ShipBook.getLogger("ImageCache")

    /** @property fileSize How large the image is in its file. [bitmap] can have fewer pixels. */
    private class Decoded(val bitmap: Bitmap, val fileSize: Size) {
        val bytes = bitmap.allocationByteCount
        val pixels = bitmap.width * bitmap.height
    }

    // By the image's file, so that it keeps its bitmap when it is moved, resized or pasted. Once
    // this is full, those not used for the longest time are dropped.
    private val kept = lruCache<String, Decoded>(maxBytes, sizeOf = { _, decoded -> decoded.bytes })

    // The files that couldn't be read the last time, so that not every draw asks for them again.
    private val unreadable: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // One file at a time: who waits for one that is being read finds it in [kept] afterwards.
    private val reading = Mutex()

    private fun decodedOf(image: Image): Decoded? = image.uri?.let { kept[it] }

    /** The bitmap kept of [image], or null if there is none. It can have fewer pixels than [image] is shown with. */
    fun bitmapOf(image: Image): Bitmap? = decodedOf(image)?.bitmap

    /** Whether [image] has no bitmap yet, but can still get one: its file hasn't failed. */
    fun isPending(image: Image): Boolean = bitmapOf(image) == null && !isUnreadable(image)

    private fun isUnreadable(image: Image): Boolean = image.uri == null || image.uri in unreadable

    /**
     * Whether a draw of [area] lacks pixels that [decodeAhead] can get, with [imagesInView] shown at [zoom].
     * Once that has read them, it doesn't.
     */
    fun lacks(imagesInView: List<Image>, zoom: Float, area: Rect): Boolean {
        val zoomToRead = zoomThatFits(imagesInView, zoom)
        return imagesInView.any {
            it.distanceTo(area) < 0 && !isUnreadable(it) && keptFor(it, zoomToRead) == null
        }
    }

    /** Reads [imagesInView] in the background, to be drawn together at [zoom]. Files that failed are tried again. */
    suspend fun decodeAhead(imagesInView: List<Image>, zoom: Float): Unit = withContext(Dispatchers.IO) {
        val zoomToRead = zoomThatFits(imagesInView, zoom)
        // With nothing to read, nobody waits for a file: a page opens while a photo of the page before is being read.
        if (imagesInView.none { it.uri != null && keptFor(it, zoomToRead) == null }) return@withContext
        // In one go: what is read for another draw in between could push some of them out again.
        reading.withLock {
            for (image in tooSharp(imagesInView, zoomToRead)) {
                ensureActive()
                read(image, zoomToRead, again = true)
            }
            // The largest copy of an image first: its bitmap mostly serves the others.
            for (image in imagesInView.sortedByDescending { it.width * it.height }) {
                ensureActive()
                read(image, zoomToRead)
            }
        }
    }

    /**
     * Reads a page's other images too, for when they come into view at [zoom]: those of [pageImages] outside
     * [areaInView], the nearest first, as many as there is memory for beside those in it.
     */
    suspend fun decodeOthers(pageImages: List<Image>, zoom: Float, areaInView: Rect): Unit = withContext(Dispatchers.IO) {
        val (inView, others) = pageImages.partition { it.distanceTo(areaInView) < 0 }
        // An image with a copy in view counts twice: this can read one too few, but never push out one in view.
        var free = maxBytes - inView.distinctBy { it.uri }.sumOf { bytesOf(it) }
        for (image in largestCopies(others.sortedBy { it.distanceTo(areaInView) })) {
            if (bytesAt(image, zoom).coerceAtMost(maxBytes.toLong()) > free) continue
            ensureActive()
            reading.withLock { read(image, zoom) }
            free -= bytesOf(image)
        }
    }

    /**
     * Reads the file of [image] to show it at [zoom], unless what is kept will do and it isn't wanted [again].
     * Call it with [reading] held.
     */
    private suspend fun read(image: Image, zoom: Float, again: Boolean = false) {
        val uri = image.uri ?: return
        if (!again && keptFor(image, zoom) != null) return
        val decoded = decode(uri, image, zoom)
        // On the main thread, so that no bitmap comes or goes during a draw. Once read, it is kept even if
        // nobody waits for it any more: the next one to ask for it doesn't read it again.
        withContext(NonCancellable + Dispatchers.Main) {
            if (decoded != null) kept.put(uri, decoded)
            if (keptFor(image, zoom) == null) unreadable += uri else unreadable -= uri
        }
    }

    /**
     * The zoom to read [imagesInView] at when they are shown at [zoom]: less if they need more memory
     * than there is. Read at [zoom], they would push each other out, and every draw would lack one.
     */
    private fun zoomThatFits(imagesInView: List<Image>, zoom: Float): Float {
        val needed = largestCopies(imagesInView).sumOf { bytesAt(it, zoom) }
        return if (needed <= maxBytes) zoom else zoom * sqrt(maxBytes / needed.toFloat())
    }

    /**
     * Those of [imagesInView] read for a closer zoom than [zoom], if they leave too little room for the
     * others. They would push each other out too.
     */
    private fun tooSharp(imagesInView: List<Image>, zoom: Float): List<Image> {
        val largest = largestCopies(imagesInView)
        if (largest.sumOf { maxOf(bytesOf(it), bytesAt(it, zoom)) } <= maxBytes) return emptyList()
        return largest.filter { bytesOf(it) > bytesAt(it, zoom) }
    }

    /** The largest copy of each image: one bitmap serves them all. */
    private fun largestCopies(images: List<Image>): List<Image> =
        images.groupBy { it.uri }.values.map { copies -> copies.maxBy { it.width * it.height } }

    /** How far this image is from [area], sideways or up and down; negative if part of it is inside. */
    private fun Image.distanceTo(area: Rect): Int =
        maxOf(x - area.right, area.left - (x + width), y - area.bottom, area.top - (y + height))

    /** How much memory the bitmap kept of [image] takes. */
    private fun bytesOf(image: Image): Long = decodedOf(image)?.bytes?.toLong() ?: 0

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
    private fun keptFor(image: Image, zoom: Float): Decoded? = decodedOf(image)?.takeIf {
        val needed = sizeToRead(image, zoom, it.fileSize)
        it.pixels >= needed.width * needed.height
    }

    /** The image in the file at [uri], as large as [image] is shown at [zoom]; null if that fails. */
    private fun decode(uri: String, image: Image, zoom: Float): Decoded? {
        lateinit var fileSize: Size
        return try {
            val bitmap = uriToBitmap(context, imageAddress(uri)) { size ->
                fileSize = size
                val target = sizeToRead(image, zoom, size)
                setTargetSize(target.width, target.height)
            } ?: return null
            // A file with more than 8 bits a colour gives twice as many bytes, which a page can't show.
            val drawn = bitmap.takeIf { it.config == Bitmap.Config.ARGB_8888 }
                ?: bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            Decoded(drawn, fileSize)
        } catch (e: OutOfMemoryError) {
            log.e("No memory to read image ${image.id} at zoom $zoom", e)
            null
        }
    }
}
