package com.ethran.notable.editor.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import androidx.core.content.FileProvider
import androidx.core.graphics.createBitmap
import com.ethran.notable.R
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.framedOnSheet
import com.ethran.notable.io.deleteThumbnails
import com.ethran.notable.io.ThumbnailQueue
import com.ethran.notable.utils.ensureNotMainThread
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

private val log = ShipBook.getLogger("bitmapUtils")

class Provider : FileProvider(R.xml.file_paths)

private const val EQUALITY_THRESHOLD = 0.01f
private const val PREVIEW_QUALITY = 85

private val colourTable by lazy { nearestColours(COLOUR_PALETTE, byLightness = false) }
private val greyTable by lazy { nearestColours(GREY_PALETTE, byLightness = true) }

private data class StorageOptimization(
    val bitmap: Bitmap,
    val format: Bitmap.CompressFormat,
    val quality: Int
)

private fun optimizeBitmapForStorage(bitmap: Bitmap): StorageOptimization {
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
        return StorageOptimization(optimized, webpLosslessFormat, 100)
    }

    // Standard color saves
    return StorageOptimization(bitmap, webpLossyFormat, PREVIEW_QUALITY)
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
fun deletePagePreviews(context: Context, pageID: String) {
    deleteThumbnails(context.cacheDir, pageID)
    previewFiles(previewsDir(context.filesDir), pageID).forEach { it.delete() }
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
 * Writes [file] through a temporary file of its own, so no reader sees it half written. [write]
 * writes the content and returns whether it did. The file is dated [capturedAtMs] if given:
 * freshness is judged by its date. Returns whether it was written.
 */
private fun writeAtomically(file: File, capturedAtMs: Long? = null, write: (OutputStream) -> Boolean): Boolean {
    file.parentFile?.mkdirs()
    val tempFile = try {
        File.createTempFile("${file.name}.", ".tmp", file.parentFile)
    } catch (e: IOException) {
        log.e("Writing ${file.name} failed: ${e.message}", e)
        return false
    }
    if (!writeWhole(tempFile, write)) return false
    if (tempFile.renameTo(file)) {
        capturedAtMs?.let(file::setLastModified)
        return true
    }
    // Gone with its page meanwhile, or the rename failed.
    if (tempFile.exists()) log.e("Writing ${file.name} failed")
    tempFile.delete()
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
    val optimized = optimizeBitmapForStorage(bitmap)
    try {
        val written = writeAtomically(File(dir, fileName), capturedAtMs) {
            optimized.bitmap.compress(optimized.format, optimized.quality, it)
        }
        if (written) {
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
 * A picture of [pageIdToLoad] of the given size: its preview at whatever scroll, if fresh, or else
 * its newest thumbnail, scaled; or a placeholder if it has neither.
 */
suspend fun loadPagePreviewOrFallback(
    context: Context,
    thumbnailQueue: ThumbnailQueue,
    pageIdToLoad: String,
    expectedWidth: Int,
    expectedHeight: Int,
    pageNumber: Int?,
    pageUpdatedAtMs: Long?
): Bitmap = withContext(Dispatchers.IO) {
    val preview = previewFiles(previewsDir(context.filesDir), pageIdToLoad)
        .filter { it.name.endsWith(".webp") && isCacheFresh(it, pageUpdatedAtMs) }
        .maxByOrNull { it.lastModified() }
    val bitmapFromDisk = preview?.let { decodeBitmapFromFile(it) }
        ?: thumbnailQueue.shownThumbnail(pageIdToLoad)?.let { thumbnail ->
            decodeBitmapFromFile(thumbnail.file) { thumbnailQueue.repair(pageIdToLoad, thumbnail) }
        }

    when {
        bitmapFromDisk == null -> {
            log.d("No persisted preview for $pageIdToLoad. Creating placeholder.")
            createPlaceholderPreview(expectedWidth, expectedHeight, pageNumber)
        }

        bitmapFromDisk.width == expectedWidth && bitmapFromDisk.height == expectedHeight -> {
            log.d("Loaded preview for page $pageIdToLoad (fits view).")
            bitmapFromDisk
        }

        else -> {
            log.i("Preview size mismatch -> scaling to ${expectedWidth}x${expectedHeight}")
            val scaled = createBitmap(
                expectedWidth, expectedHeight, bitmapFromDisk.config ?: Bitmap.Config.ARGB_8888
            )
            val canvas = Canvas(scaled)
            val paint = Paint().apply {
                isAntiAlias = true
                isFilterBitmap = true
                isDither = true
            }
            val srcRect = Rect(0, 0, bitmapFromDisk.width, bitmapFromDisk.height)
            val destRect = Rect(0, 0, expectedWidth, expectedHeight)
            canvas.drawBitmap(bitmapFromDisk, srcRect, destRect, paint)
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

// An unreadable full-screen preview is deleted. Thumbnails use the queue's version check.
private fun decodeBitmapFromFile(file: File, onFailure: () -> Unit = { file.delete() }): Bitmap? {
    if (file.length() == 0L) {
        log.w("decodeBitmapFromFile: file is zero bytes: ${file.name}")
        onFailure()
        return null
    }
    val bitmap = try {
        BitmapFactory.decodeFile(file.absolutePath)
    } catch (e: Exception) {
        log.e("decodeBitmapFromFile: Exception while loading bitmap: ${e.message}")
        null
    }
    if (bitmap == null) {
        log.w("decodeBitmapFromFile: failed to decode bitmap from ${file.name}")
        onFailure()
    } else {
        log.d("decodeBitmapFromFile: loaded cached preview '${file.name}'")
    }
    return bitmap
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
