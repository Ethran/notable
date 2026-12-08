package com.ethran.notable.editor.utils

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.content.FileProvider
import com.ethran.notable.R
import com.ethran.notable.io.PictureKey
import com.ethran.notable.io.deleteThumbnails
import com.ethran.notable.io.thumbnailFile
import com.ethran.notable.utils.ensureNotMainThread
import io.shipbook.shipbooksdk.ShipBook
import java.io.File

private val log = ShipBook.getLogger("bitmapUtils")

class Provider : FileProvider(R.xml.file_paths)

private val colourTable by lazy { nearestColours(COLOUR_PALETTE, byLightness = false) }
private val greyTable by lazy { nearestColours(GREY_PALETTE, byLightness = true) }

/** Deletes [pageID]'s pictures. */
fun deletePagePreviews(filesDir: File, pageID: String) {
    deleteThumbnails(filesDir, pageID)
}

/**
 * Writes [bitmap] to [file] in the colours of a picture, through a temporary file of its own, so
 * no reader sees it half written: the 16 of [COLOUR_PALETTE] on a colour screen, the 4 greys of
 * [GREY_PALETTE] on a monochrome one, where colours are shown as greys anyway. Returns whether it
 * was written.
 */
private fun writePicture(file: File, bitmap: Bitmap): Boolean {
    val colour = DeviceCompat.isColorDevice()
    val palette = if (colour) COLOUR_PALETTE else GREY_PALETTE
    val table = if (colour) colourTable else greyTable
    val width = bitmap.width
    val pixels = IntArray(width)
    file.parentFile?.mkdirs()
    var tempFile: File? = null
    try {
        tempFile = File.createTempFile("${file.name}.", ".tmp", file.parentFile)
        tempFile.outputStream().buffered().use { out ->
            writePalettePng(out, width, bitmap.height, palette) { y, indices ->
                bitmap.getPixels(pixels, 0, width, 0, y, width, 1)
                for (x in 0 until width) indices[x] = table[colourIndex(pixels[x])]
            }
        }
        if (tempFile.length() > 0 && tempFile.renameTo(file)) return true
        // Deleted with its page meanwhile: not an error, the caller finds the page gone.
        if (!tempFile.exists()) return false
        log.e("Writing ${file.name} failed")
    } catch (e: Exception) {
        log.e("Writing ${file.name} failed: ${e.message}", e)
    }
    tempFile?.delete()
    return false
}

/**
 * The picture of [pageId] at [key], the page's key now, to paint the page with until its strokes
 * are drawn ([com.ethran.notable.io.thumbnailFile]): at the screen's width, or at half of it if the
 * page was not visited nearby. Never one of another key: an outdated picture would show what the
 * page no longer has. Null if there is none that can be decoded; a broken one goes to [discard]
 * with its date before the read, to be deleted unless it was replaced since, so the page's next
 * check renders it again.
 */
fun loadPagePicture(
    filesDir: File,
    pageId: String,
    key: PictureKey?,
    discard: (file: File, modified: Long) -> Unit,
): Bitmap? {
    ensureNotMainThread("loadPagePicture")
    if (key == null) return null
    val file = thumbnailFile(filesDir, pageId, key)?.takeIf { it.exists() } ?: return null
    val modified = file.lastModified()
    BitmapFactory.decodeFile(file.path)?.let { return it }
    log.w("loadPagePicture: ${file.name} of page $pageId can't be decoded")
    discard(file, modified)
    return null
}

/** The width of the picture in [file], read from its header; null if it has none that can be read. */
fun storedPictureWidth(file: File): Int? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, options)
    return options.outWidth.takeIf { it > 0 }
}

/**
 * Writes [bitmap], a page rendered at the width to store, to [file] in the colours of a picture,
 * replacing it whole or not at all. Returns whether it was written.
 */
fun writeThumbnail(bitmap: Bitmap, file: File): Boolean {
    ensureNotMainThread("writeThumbnail")
    val start = System.currentTimeMillis()
    val written = writePicture(file, bitmap)
    log.d("Wrote ${file.name}: ${bitmap.width}x${bitmap.height}, ${file.length() / 1024} KiB in ${System.currentTimeMillis() - start} ms")
    return written
}
