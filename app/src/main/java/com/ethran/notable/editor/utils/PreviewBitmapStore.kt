package com.ethran.notable.editor.utils

import android.content.Context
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
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.framedOnSheet
import com.ethran.notable.io.deleteThumbnails
import com.ethran.notable.io.latestThumbnail
import com.ethran.notable.io.thumbnailFile
import com.ethran.notable.utils.ensureNotMainThread
import io.shipbook.shipbooksdk.ShipBook
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

private val log = ShipBook.getLogger("bitmapUtils")

class Provider : FileProvider(R.xml.file_paths)

private const val EQUALITY_THRESHOLD = 0.01f
const val THUMBNAIL_WIDTH = 500
private const val THUMBNAIL_QUALITY = 60
private const val PREVIEW_QUALITY = 85

private data class StorageOptimization(
    val bitmap: Bitmap,
    val format: Bitmap.CompressFormat,
    val quality: Int
)

private fun optimizeBitmapForStorage(
    bitmap: Bitmap,
    isThumbnail: Boolean
): StorageOptimization {
    // Grayscale or color depending on the device.
    val isColor = DeviceCompat.isColorDevice()
    val isOnyx = DeviceCompat.isOnyxDevice

    if (!isColor || isOnyx) {
        val config = Bitmap.Config.RGB_565
        val optimized = createBitmap(bitmap.width, bitmap.height, config)
        val canvas = Canvas(optimized)
        val paint = Paint().apply {
            if (!isColor) {
                colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
            }
        }
        canvas.drawBitmap(bitmap, 0f, 0f, paint)

        // WebP Lossless generates excellent small files for UI/grayscale handwriting.
        // When choosing lossless WEBP, the compression effort uses exactly `100` to yield smallest file.
        val format = if (!isThumbnail) webpLosslessFormat else webpLossyFormat
        val quality = if (!isThumbnail) 100 else THUMBNAIL_QUALITY

        return StorageOptimization(optimized, format, quality)
    }

    // Standard color saves
    val quality = if (isThumbnail) THUMBNAIL_QUALITY else PREVIEW_QUALITY
    return StorageOptimization(bitmap, webpLossyFormat, quality)
}

private fun previewsDir(filesDir: File): File = File(filesDir, "pages/previews/full")

// [pageID]'s previews in [dir], whatever scroll they were captured at, with a write in progress.
private fun previewFiles(dir: File, pageID: String): List<File> =
    dir.listFiles { f -> f.name.startsWith("$pageID-") }?.toList().orEmpty()

/**
 * The name of [pageID]'s preview captured at [viewport]. It carries the scroll, rounded to whole
 * pixels, since the page opens at the scroll it was left at, which on a sheet wider than the view
 * may be any x within it.
 */
private fun previewFileName(pageID: String, viewport: PageViewport): String =
    "$pageID-sx${viewport.scroll.x.roundToInt()}-sy${viewport.scroll.y.roundToInt()}.webp"

/** Deletes [pageID]'s thumbnail and previews, whatever scroll they were captured at. */
fun deletePagePreviews(filesDir: File, pageID: String) {
    deleteThumbnails(filesDir, pageID)
    previewFiles(previewsDir(filesDir), pageID).forEach { it.delete() }
}

private fun isEqApprox(a: Float, b: Float): Boolean = abs(a - b) <= EQUALITY_THRESHOLD

/**
 * Whether a view [viewWidth] x [viewHeight] at [viewport] makes the page's preview: unzoomed, where
 * the page opens. That is its left edge, or, on a page with a [sheet], the sheet framed
 * ([framedOnSheet]).
 */
fun canSavePreview(viewport: PageViewport, sheet: SheetSize?, viewWidth: Int, viewHeight: Int): Boolean {
    if (!isEqApprox(viewport.zoom, 1f)) return false
    if (sheet == null) return isEqApprox(viewport.scroll.x, 0f)
    val framed = framedOnSheet(viewport, sheet, viewWidth, viewHeight).scroll
    return isEqApprox(viewport.scroll.x, framed.x) && isEqApprox(viewport.scroll.y, framed.y)
}

private fun isCacheFresh(file: File, pageUpdatedAtMs: Long?): Boolean {
    return pageUpdatedAtMs == null || pageUpdatedAtMs <= 0 || file.lastModified() >= pageUpdatedAtMs
}

private val webpLossyFormat get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
    Bitmap.CompressFormat.WEBP_LOSSY else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP

private val webpLosslessFormat get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
    Bitmap.CompressFormat.WEBP_LOSSLESS else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP

/**
 * Writes [optimized] to [file] through a temporary file of its own, so no reader sees it half
 * written. The file is dated [capturedAtMs] if given: freshness is judged by its date, and an edit
 * made while it was written is not in it. Returns whether it was written.
 */
private fun writeWebp(file: File, optimized: StorageOptimization, capturedAtMs: Long? = null): Boolean {
    file.parentFile?.mkdirs()
    var tempFile: File? = null
    try {
        tempFile = File.createTempFile("${file.name}.", ".tmp", file.parentFile)
        val compressed = tempFile.outputStream().buffered().use {
            optimized.bitmap.compress(optimized.format, optimized.quality, it)
        }
        if (compressed && tempFile.length() > 0 && tempFile.renameTo(file)) {
            capturedAtMs?.let(file::setLastModified)
            return true
        }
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
 * Saves [bitmap], the view of [pageID] at [viewport] as it was at [capturedAtMs], as the page's
 * preview in place of the ones captured at other scrolls. The caller checks [canSavePreview].
 */
fun saveHQPagePreview(
    context: Context, bitmap: Bitmap, pageID: String, viewport: PageViewport, capturedAtMs: Long
) {
    ensureNotMainThread("saveHQPagePreview")

    val dir = previewsDir(context.filesDir).apply { mkdirs() }
    val fileName = previewFileName(pageID, viewport)
    val optimized = optimizeBitmapForStorage(bitmap, isThumbnail = false)
    try {
        if (writeWebp(File(dir, fileName), optimized, capturedAtMs)) {
            log.d("saveHQPagePreview: saved $fileName")
            previewFiles(dir, pageID).filter { it.name != fileName }.forEach { it.delete() }
        }
    } finally {
        if (optimized.bitmap != bitmap) optimized.bitmap.recycle()
    }
}

/**
 * [pageID]'s preview captured at [viewport], if a view of it there makes one ([canSavePreview]), it
 * exists, and it is newer than [pageUpdatedAtMs].
 */
fun loadHQPagePreview(
    context: Context,
    pageID: String,
    viewport: PageViewport,
    sheet: SheetSize?,
    viewWidth: Int,
    viewHeight: Int,
    pageUpdatedAtMs: Long?,
): Bitmap? {
    if (!canSavePreview(viewport, sheet, viewWidth, viewHeight)) return null
    val file = File(previewsDir(context.filesDir), previewFileName(pageID, viewport))
    if (!file.exists()) {
        log.i("loadHQPagePreview: no preview ${file.name}")
        return null
    }
    if (!isCacheFresh(file, pageUpdatedAtMs)) {
        log.i("loadHQPagePreview: preview ${file.name} is stale")
        return null
    }
    return decodeBitmapFromFile(file)
}

/**
 * The thumbnail of [pageId] to paint the page with until its strokes are drawn: the one of
 * [revision] if there is one, or else the newest. Null if it has none, or the file can't be
 * decoded; a broken file is left to [com.ethran.notable.io.ThumbnailGenerator], which renders it
 * again when a card shows it.
 */
fun loadThumbnail(filesDir: File, pageId: String, revision: Long?): Bitmap? {
    ensureNotMainThread("loadThumbnail")
    val file = revision?.let { thumbnailFile(filesDir, pageId, it) }?.takeIf { it.exists() }
        ?: latestThumbnail(filesDir, pageId)
        ?: return null
    val bitmap = BitmapFactory.decodeFile(file.path)
    if (bitmap == null) log.w("loadThumbnail: ${file.name} of page $pageId can't be decoded")
    return bitmap
}

// Decodes [file], deleting it if it is empty or can't be decoded.
private fun decodeBitmapFromFile(file: File): Bitmap? {
    if (file.length() == 0L) {
        log.w("decodeBitmapFromFile: file is zero bytes, deleting: ${file.name}")
        file.delete()
        return null
    }
    return try {
        val imgBitmap = BitmapFactory.decodeFile(file.absolutePath)
        if (imgBitmap != null) {
            log.d("decodeBitmapFromFile: loaded cached preview '${file.name}'")
            imgBitmap
        } else {
            log.w("decodeBitmapFromFile: failed to decode bitmap from ${file.name}, deleting")
            file.delete()
            null
        }
    } catch (e: Exception) {
        log.e("decodeBitmapFromFile: Exception while loading bitmap: ${e.message}")
        file.delete()
        null
    }
}

/**
 * Writes [bitmap] scaled to [THUMBNAIL_WIDTH] wide to [file], replacing it whole or not at all.
 * Returns whether it was written.
 */
fun writeThumbnail(bitmap: Bitmap, file: File): Boolean {
    ensureNotMainThread("writeThumbnail")
    val ratio = bitmap.height.toFloat() / bitmap.width.toFloat()
    val scaledBitmap = bitmap.scale(THUMBNAIL_WIDTH, (THUMBNAIL_WIDTH * ratio).toInt().coerceAtLeast(1), false)
    val optimized = optimizeBitmapForStorage(scaledBitmap, isThumbnail = true)
    try {
        return writeWebp(file, optimized)
    } finally {
        if (optimized.bitmap != scaledBitmap) optimized.bitmap.recycle()
        if (scaledBitmap != bitmap) scaledBitmap.recycle()
    }
}
