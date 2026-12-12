package com.ethran.notable.editor.utils

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import androidx.core.graphics.createBitmap
import com.ethran.notable.io.ThumbnailQueue
import com.ethran.notable.utils.ensureNotMainThread
import io.shipbook.shipbooksdk.ShipBook
import java.io.File
import java.io.OutputStream
import kotlin.math.min

private val log = ShipBook.getLogger("ThumbnailBitmaps")

private val colourTable by lazy { nearestColours(COLOUR_PALETTE, byLightness = false) }
private val greyTable by lazy { nearestColours(GREY_PALETTE, byLightness = true) }

/** The width of the thumbnail in [file], read from its header; null if it can't be read. */
fun storedThumbnailWidth(file: File): Int? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, options)
    return options.outWidth.takeIf { it > 0 }
}

/** Fits [pageIdToLoad]'s newest thumbnail in the view, or builds a placeholder. */
internal fun loadThumbnailForScrub(
    thumbnailQueue: ThumbnailQueue,
    pageIdToLoad: String,
    expectedWidth: Int,
    expectedHeight: Int,
    pageNumber: Int?,
): Bitmap {
    ensureNotMainThread("loadThumbnailForScrub")
    val bitmapFromDisk = thumbnailQueue.shownThumbnail(pageIdToLoad)?.let { thumbnail ->
        decodeThumbnail(thumbnail.file) { thumbnailQueue.repair(pageIdToLoad, thumbnail) }
    }

    return when {
        bitmapFromDisk == null -> {
            log.d("No thumbnail for page $pageIdToLoad, showing a placeholder")
            createPlaceholderPreview(expectedWidth, expectedHeight, pageNumber)
        }

        bitmapFromDisk.width == expectedWidth && bitmapFromDisk.height == expectedHeight -> {
            log.d("Thumbnail of page $pageIdToLoad fits the view")
            bitmapFromDisk
        }

        else -> {
            log.d("Scaling the thumbnail of page $pageIdToLoad to ${expectedWidth}x${expectedHeight}")
            val scaled = createBitmap(
                expectedWidth, expectedHeight, bitmapFromDisk.config ?: Bitmap.Config.ARGB_8888
            )
            val canvas = Canvas(scaled).apply { drawColor(Color.LTGRAY) }
            val paint = Paint().apply {
                isAntiAlias = true
                isFilterBitmap = true
                isDither = true
            }
            val scale = min(expectedWidth.toFloat() / bitmapFromDisk.width, expectedHeight.toFloat() / bitmapFromDisk.height)
            val width = bitmapFromDisk.width * scale
            val height = bitmapFromDisk.height * scale
            val left = (expectedWidth - width) / 2
            val top = (expectedHeight - height) / 2
            canvas.drawBitmap(bitmapFromDisk, null, RectF(left, top, left + width, top + height), paint)
            bitmapFromDisk.recycle()
            scaled
        }
    }
}

private fun createPlaceholderPreview(
    width: Int, height: Int, pageNumber: Int?
): Bitmap {
    val bmp = createBitmap(width.coerceAtLeast(1), height.coerceAtLeast(1))
    val canvas = Canvas(bmp)
    canvas.drawColor(Color.WHITE)

    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.DKGRAY
        textAlign = Paint.Align.CENTER
        textSize = (min(width, height) * 0.05f).coerceAtLeast(16f)
    }
    val msg = pageNumber?.let { "Page $it — No Preview" } ?: "No Preview"

    val fm = paint.fontMetrics
    val x = width / 2f
    val y = height / 2f - (fm.ascent + fm.descent) / 2f
    canvas.drawText(msg, x, y, paint)

    return bmp
}

internal fun decodeThumbnail(file: File, onFailure: () -> Unit): Bitmap? {
    if (file.length() == 0L) {
        log.w("decodeThumbnail: file is zero bytes: ${file.name}")
        onFailure()
        return null
    }
    val bitmap = try {
        BitmapFactory.decodeFile(file.absolutePath)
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
