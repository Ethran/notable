package com.ethran.notable.editor.utils

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.ethran.notable.utils.ensureNotMainThread
import io.shipbook.shipbooksdk.ShipBook
import java.io.File
import java.io.OutputStream

private val log = ShipBook.getLogger("ThumbnailBitmaps")

private val colourTable by lazy { nearestColours(COLOUR_PALETTE, byLightness = false) }
private val greyTable by lazy { nearestColours(GREY_PALETTE, byLightness = true) }

/** The width of the thumbnail in [file], read from its header; null if it can't be read. */
fun storedThumbnailWidth(file: File): Int? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, options)
    return options.outWidth.takeIf { it > 0 }
}

/** Reads the thumbnail in [file], scaled down to [maxWidth] if it is wider. Calls [onFailure] and returns null if it can't be read. */
internal fun decodeThumbnail(file: File, maxWidth: Int? = null, onFailure: () -> Unit): Bitmap? {
    if (file.length() == 0L) {
        log.w("decodeThumbnail: file is zero bytes: ${file.name}")
        onFailure()
        return null
    }
    val bitmap = try {
        val storedWidth = maxWidth?.let { storedThumbnailWidth(file) } ?: 0
        // Android scales by the ratio of the densities.
        val options = BitmapFactory.Options().apply {
            if (maxWidth != null && storedWidth > maxWidth) {
                inDensity = storedWidth
                inTargetDensity = maxWidth
            }
        }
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
    return bitmap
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
