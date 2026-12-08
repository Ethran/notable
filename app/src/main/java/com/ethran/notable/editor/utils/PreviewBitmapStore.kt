package com.ethran.notable.editor.utils

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.os.Build
import androidx.core.content.FileProvider
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import com.ethran.notable.R
import com.ethran.notable.io.PictureKey
import com.ethran.notable.io.deletePagePictures
import com.ethran.notable.io.deleteThumbnails
import com.ethran.notable.io.pagePictureFile
import com.ethran.notable.io.thumbnailFile
import com.ethran.notable.utils.ensureNotMainThread
import io.shipbook.shipbooksdk.ShipBook
import java.io.File

private val log = ShipBook.getLogger("bitmapUtils")

class Provider : FileProvider(R.xml.file_paths)

const val THUMBNAIL_WIDTH = 500

// Lossless WebP effort, from 0 (fast) to 100 (small). On a NoteAir4C, at screen width, 75 gave the
// files of 100 in about half the encode time (190-400 ms against up to 820 ms); 50 and below grew
// some files to twice the size. Lossless keeps thin and pale lines that lossy WebP softens.
private const val LOSSLESS_EFFORT = 75

/**
 * [bitmap] as stored: desaturated on a monochrome screen, as it is shown there. The caller recycles
 * the result if it is not [bitmap].
 */
private fun forStorage(bitmap: Bitmap): Bitmap {
    if (DeviceCompat.isColorDevice()) return bitmap
    return createBitmap(bitmap.width, bitmap.height).also {
        val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) }) }
        Canvas(it).drawBitmap(bitmap, 0f, 0f, paint)
    }
}

/** Deletes [pageID]'s thumbnails and pictures. */
fun deletePagePreviews(filesDir: File, pageID: String) {
    deleteThumbnails(filesDir, pageID)
    deletePagePictures(filesDir, pageID)
}

/**
 * Writes [bitmap] to [file] as lossless WebP through a temporary file of its own, so no reader
 * sees it half written. Returns whether it was written.
 */
private fun writeWebp(file: File, bitmap: Bitmap): Boolean {
    // Before API 30 the one WebP encoder is lossless at quality 100 only.
    val (format, quality) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        Bitmap.CompressFormat.WEBP_LOSSLESS to LOSSLESS_EFFORT
    else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP to 100
    val stored = forStorage(bitmap)
    file.parentFile?.mkdirs()
    var tempFile: File? = null
    try {
        tempFile = File.createTempFile("${file.name}.", ".tmp", file.parentFile)
        val compressed = tempFile.outputStream().buffered().use { stored.compress(format, quality, it) }
        if (compressed && tempFile.length() > 0 && tempFile.renameTo(file)) return true
        // Deleted with its page meanwhile: not an error, the caller finds the page gone.
        if (!tempFile.exists()) return false
        log.e("Writing ${file.name} failed")
    } catch (e: Exception) {
        log.e("Writing ${file.name} failed: ${e.message}", e)
    } finally {
        if (stored !== bitmap) stored.recycle()
    }
    tempFile?.delete()
    return false
}

/**
 * The best picture of [pageId] at [key], the page's key now, to paint the page with until its
 * strokes are drawn: its picture at the screen's width, or else its thumbnail. Never one of
 * another key: an outdated picture would show what the page no longer has. Null if there is none,
 * or the file can't be decoded; a broken thumbnail is left to
 * [com.ethran.notable.io.ThumbnailGenerator], which renders it again when a card shows it.
 */
fun loadPagePicture(filesDir: File, pageId: String, key: PictureKey?): Bitmap? {
    ensureNotMainThread("loadPagePicture")
    if (key == null) return null
    val file = listOfNotNull(pagePictureFile(filesDir, pageId, key), thumbnailFile(filesDir, pageId, key))
        .firstOrNull { it.exists() } ?: return null
    val bitmap = BitmapFactory.decodeFile(file.path)
    if (bitmap == null) log.w("loadPagePicture: ${file.name} of page $pageId can't be decoded")
    return bitmap
}

/** Writes [bitmap], a page rendered at the screen's width, to [file]. Returns whether it was written. */
fun writePagePicture(bitmap: Bitmap, file: File): Boolean {
    ensureNotMainThread("writePagePicture")
    return writeWebp(file, bitmap)
}

/**
 * Writes [bitmap] scaled to [THUMBNAIL_WIDTH] wide to [file], replacing it whole or not at all.
 * Returns whether it was written.
 */
fun writeThumbnail(bitmap: Bitmap, file: File): Boolean {
    ensureNotMainThread("writeThumbnail")
    val ratio = bitmap.height.toFloat() / bitmap.width.toFloat()
    val scaled = bitmap.scale(THUMBNAIL_WIDTH, (THUMBNAIL_WIDTH * ratio).toInt().coerceAtLeast(1), true)
    try {
        return writeWebp(file, scaled)
    } finally {
        if (scaled !== bitmap) scaled.recycle()
    }
}
