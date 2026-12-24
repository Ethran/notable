package com.ethran.notable.editor.utils

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.ethran.notable.utils.ensureNotMainThread
import io.shipbook.shipbooksdk.ShipBook
import java.io.File
import java.io.OutputStream

private val log = ShipBook.getLogger("ThumbnailBitmaps")

// How many times wider than it shows a thumbnail is read. Reading one smaller skips pixels, which breaks
// up lines about as thin as what is skipped.
private const val READ_WIDER = 4

private val colourTable by lazy { nearestColours(COLOUR_PALETTE, byLightness = false) }
private val greyTable by lazy { nearestColours(GREY_PALETTE, byLightness = true) }

/** The width of the thumbnail in [file], read from its header; null if it can't be read. */
fun storedThumbnailWidth(file: File): Int? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, options)
    return options.outWidth.takeIf { it > 0 }
}

/**
 * Decodes the thumbnail in [file]; null if that fails. With [width], one stored wider is made smaller, by a
 * power of two, but at least that wide.
 */
internal fun decodeThumbnail(file: File, width: Int? = null, onFailure: () -> Unit): Bitmap? {
    if (file.length() == 0L) {
        log.w("decodeThumbnail: file is zero bytes: ${file.name}")
        onFailure()
        return null
    }
    val options = BitmapFactory.Options()
    if (width != null) options.inSampleSize = thumbnailSampleSize(storedThumbnailWidth(file) ?: 0, width)
    val bitmap = try {
        BitmapFactory.decodeFile(file.absolutePath, options)
    } catch (e: Exception) {
        log.e("decodeThumbnail: Exception while loading bitmap: ${e.message}")
        null
    }
    if (bitmap == null) {
        log.w("decodeThumbnail: failed to decode bitmap from ${file.name}")
        onFailure()
    } else {
        log.d("decodeThumbnail: loaded '${file.name}'")
    }
    return if (bitmap != null && width != null) halvedTo(width.coerceAtLeast(1), bitmap) else bitmap
}

/** The `inSampleSize` to read a thumbnail [stored] pixels wide with, to show it [width] wide. */
internal fun thumbnailSampleSize(stored: Int, width: Int): Int =
    (stored / (width * READ_WIDER).coerceAtLeast(1)).takeHighestOneBit().coerceAtLeast(1)

/** [bitmap] halved for as long as it stays [width] wide. Filtered, that averages its pixels. */
private fun halvedTo(width: Int, bitmap: Bitmap): Bitmap {
    var smaller = bitmap
    while (smaller.width / 2 >= width) {
        val half = Bitmap.createScaledBitmap(smaller, smaller.width / 2, (smaller.height / 2).coerceAtLeast(1), true)
        smaller.recycle()
        smaller = half
    }
    return smaller
}

/**
 * Writes [file] in place, for a file no reader opens while it is written. [write] writes the
 * content and returns whether it did. On a failure the file is deleted. Returns whether it was
 * written.
 */
private fun writeWhole(file: File, write: (OutputStream) -> Boolean): Boolean {
    try {
        val written = file.outputStream().buffered().use(write)
        if (written && file.length() > 0) return true
        // Deleted with its page meanwhile: not an error, the caller finds the page gone.
        if (!file.exists()) return false
        log.e("Writing ${file.name} failed")
    } catch (e: Exception) {
        log.e("Writing ${file.name} failed: ${e.message}", e)
    }
    file.delete()
    return false
}

/**
 * Writes [bitmap] to [file] as a thumbnail: a PNG in [COLOUR_PALETTE], or [GREY_PALETTE] on a
 * monochrome screen. [file] is a staging file, which no reader opens until it is published, so it
 * is written in place. Returns whether it was written.
 */
fun writeThumbnail(bitmap: Bitmap, file: File): Boolean {
    ensureNotMainThread("writeThumbnail")
    val start = System.currentTimeMillis()
    val colour = DeviceCompat.isColorDevice()
    val palette = if (colour) COLOUR_PALETTE else GREY_PALETTE
    val table = if (colour) colourTable else greyTable
    val width = bitmap.width
    val pixels = IntArray(width)
    file.parentFile?.mkdirs()
    val written = writeWhole(file) { out ->
        writePalettePng(out, width, bitmap.height, palette) { y, indices ->
            bitmap.getPixels(pixels, 0, width, 0, y, width, 1)
            for (x in 0 until width) indices[x] = table[colourIndex(pixels[x])]
        }
        true
    }
    if (written) {
        log.d("Wrote ${file.name}: ${bitmap.width}x${bitmap.height}, ${file.length() / 1024} KiB in ${System.currentTimeMillis() - start} ms")
    }
    return written
}
