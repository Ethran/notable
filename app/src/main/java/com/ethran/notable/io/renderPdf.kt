package com.ethran.notable.io

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.annotation.WorkerThread
import androidx.core.graphics.createBitmap
import com.artifex.mupdf.fitz.Cookie
import com.artifex.mupdf.fitz.DisplayList
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import io.shipbook.shipbooksdk.Log
import io.shipbook.shipbooksdk.ShipBook
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/* -----------------------------------------------------------------------
 *  PDF single-page rendering helpers (Android PdfRenderer + MuPDF).
 *
 *  Notes:
 *   - targetWidthPx is the logical target width; we internally oversample.
 *   - clipOut (if provided) is expressed in the OUTPUT pixel space of the fully
 *     scaled page (i.e. after applying targetWidth + oversample).
 *   - MuPDF path tries partial rendering by translating matrix; if that fails,
 *     it falls back to full render + crop.
 * ---------------------------------------------------------------------- */

private val log = ShipBook.getLogger("renderPdf")

private val CLIP_THREADS = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
private const val COOKIE_POLL_MS = 25L

private val clipThreadIds = AtomicInteger()
private val clipExecutor: ExecutorService = Executors.newFixedThreadPool(CLIP_THREADS) { runnable ->
    Thread(runnable, "pdf-clips-${clipThreadIds.incrementAndGet()}").apply { isDaemon = true }
}

/* ---------------------- Android native (alpha) ----------------------- */

/**
 * Render a single page using Android's PdfRenderer.
 *
 * @param file PDF file.
 * @param pageIndex zero-based page index.
 * @param targetWidthPx Desired logical width (without oversample).
 * @param resolutionModifier Extra multiplier (oversample) for sharpness (1.0–2.0 typical).
 * @param clipOut Optional output-clip in pixel space of the *scaled full page*.
 */
@WorkerThread
fun renderPdfPageAndroid(
    file: File,
    pageIndex: Int,
    targetWidthPx: Int,
    resolutionModifier: Float = 1.2f,
    clipOut: Rect? = null
): Bitmap? {
    if (!file.exists()) {
        log.e("AndroidPdf: file not found: ${file.absolutePath}")
        return null
    }
    if (targetWidthPx <= 0) {
        log.e("AndroidPdf: invalid targetWidthPx=$targetWidthPx")
        return null
    }
    if (resolutionModifier <= 1.0f) {
        log.w("Are you sure you want to use low resolution modifier?: $resolutionModifier")
    }

    val safeResolution = resolutionModifier.coerceIn(0.5f, 3f)

    var pfd: ParcelFileDescriptor? = null
    var renderer: PdfRenderer? = null
    try {
        pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        renderer = PdfRenderer(pfd)

        if (pageIndex !in 0 until renderer.pageCount) {
            log.e("AndroidPdf: invalid pageIndex=$pageIndex (count=${renderer.pageCount})")
            return null
        }

        renderer.openPage(pageIndex).use { page ->
            // Page intrinsic size (pixels at 72dpi baseline)
            val pageW = page.width
            val pageH = page.height
            if (pageW <= 0 || pageH <= 0) {
                log.e("AndroidPdf: invalid intrinsic size $pageW x $pageH")
                return null
            }

            val scale = (targetWidthPx.toFloat() / pageW) * safeResolution
            val fullOutW = (pageW * scale).roundToInt().coerceAtLeast(1)
            val fullOutH = (pageH * scale).roundToInt().coerceAtLeast(1)

            var bitmap = createBitmap(fullOutW, fullOutH)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

            val sanitized = sanitizeClip(clipOut, fullOutW, fullOutH)
            if (sanitized != null && (sanitized.width() != fullOutW || sanitized.height() != fullOutH)) {
                bitmap = bitmap.cropTo(sanitized) ?: return bitmap
            }
            return bitmap
        }
    } catch (oom: OutOfMemoryError) {
        log.e("AndroidPdf: OOM rendering page $pageIndex: ${oom.message}")
    } catch (e: Exception) {
        log.e("AndroidPdf: Error rendering page $pageIndex: ${e.message}", e)
    } finally {
        try { renderer?.close() } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
    }
    return null
}
/* ---------------------------- MuPDF Path ----------------------------- */

@WorkerThread
fun renderPdfPageMuPdf(
    path: String,
    pageIndex: Int,
    targetWidthPx: Int,
    resolutionModifier: Float = 1.2f,
    clipOut: Rect? = null
): Bitmap? {
    val file = File(path)
    if (!file.exists()) {
        log.e("MuPdf: File not found: $path")
        return null
    }
    if (targetWidthPx <= 0) {
        log.e("MuPdf: invalid targetWidthPx=$targetWidthPx")
        return null
    }

    val safeResolution = resolutionModifier.coerceIn(0.5f, 3f)
    var doc: Document? = null
    try {
        doc = Document.openDocument(file.absolutePath)
        val pageCount = doc.countPages()
        if (pageIndex !in 0 until pageCount) {
            log.w("MuPdf: invalid pageIndex=${pageIndex + 1} (count=$pageCount)")
            return null
        }

        val page = doc.loadPage(pageIndex)
        try {
            val bounds = page.bounds

            val pageWpt = (bounds.x1 - bounds.x0)
            val pageHpt = (bounds.y1 - bounds.y0)
            if (pageWpt <= 0f || pageHpt <= 0f) {
                log.e("MuPdf: invalid page bounds: $bounds")
                return null
            }

            val scale = (targetWidthPx.toFloat() / pageWpt) * safeResolution
            val fullOutW = (pageWpt * scale).roundToInt().coerceAtLeast(1)
            val fullOutH = (pageHpt * scale).roundToInt().coerceAtLeast(1)

            val sanitizedClip = sanitizeClip(clipOut, fullOutW, fullOutH)

            var bitmap: Bitmap

            // Attempt partial render if clip is valid and smaller than full
            if (sanitizedClip != null && (sanitizedClip.width() != fullOutW || sanitizedClip.height() != fullOutH)) {
                try {
                    val outW = sanitizedClip.width()
                    val outH = sanitizedClip.height()
                    bitmap = createBitmap(outW, outH)

                    // Translate matrix so that the clip region is positioned at (0,0)
                    val txPdf = sanitizedClip.left / scale
                    val tyPdf = sanitizedClip.top / scale
                    val matrix = Matrix(scale, scale).apply {
                        // Negative translation to shift desired region into origin
                        translate(-txPdf, -tyPdf)
                    }

                    AndroidDrawDevice(bitmap).useSafely { dev ->
                        page.run(dev, matrix, null)
                    }
                    return bitmap
                } catch (t: Throwable) {
                    log.w("MuPdf: partial render optimization failed (${t.message}), falling back.")
                    // fall through to full render path
                }
            }

            // Full render path
            bitmap = createBitmap(fullOutW, fullOutH)
            AndroidDrawDevice(bitmap).useSafely { dev ->
                val matrix = Matrix(scale, scale)
                page.run(dev, matrix, null)
            }

            if (sanitizedClip != null) {
                bitmap = bitmap.cropTo(sanitizedClip) ?: return bitmap
            }
            return bitmap
        } finally {
            page.destroy()
        }
    } catch (oom: OutOfMemoryError) {
        log.e("MuPdf: OOM rendering page $pageIndex: ${oom.message}")
    } catch (e: NoClassDefFoundError) {
        log.e("MuPdf: Fitz classes not found (missing dependency).", e)
    } catch (e: Exception) {
        log.e("MuPdf: Error rendering page $pageIndex: ${e.message}", e)
    } finally {
        doc?.destroy()
    }
    return null
}

/* ============================ Helpers ============================= */

/**
 * Returns a sanitized clip rectangle clamped to [0, w] x [0, h], or null if the
 * provided clip is null or empty/invalid after clamping.
 */
private fun sanitizeClip(clip: Rect?, w: Int, h: Int): Rect? {
    if (clip == null) return null
    if (w <= 0 || h <= 0) return null
    val r = Rect(
        clip.left.coerceIn(0, w),
        clip.top.coerceIn(0, h),
        clip.right.coerceIn(0, w),
        clip.bottom.coerceIn(0, h)
    )
    return if (r.width() > 0 && r.height() > 0) r else null
}

/**
 * Crops the bitmap to [rect]. Returns a new bitmap or (on failure) the original.
 * If an error occurs, logs and returns the original (unrecycled).
 */
private fun Bitmap.cropTo(rect: Rect): Bitmap? {
    if (rect.left == 0 && rect.top == 0 && rect.width() == width && rect.height() == height) return this
    return try {
        val cropped = Bitmap.createBitmap(this, rect.left, rect.top, rect.width(), rect.height())
        // Recycle original only if successful
        this.recycle()
        cropped
    } catch (e: Exception) {
        log.e("Crop failed: ${e.message}", e)
        this
    }
}

/**
 * Tries to call close() or destroy() if present.
 */
private fun closeQuietly(obj: Any?) {
    if (obj == null) return
    try {
        val cls = obj.javaClass
        val mClose = cls.methods.firstOrNull { it.name == "close" && it.parameterCount == 0 }
        if (mClose != null) {
            mClose.invoke(obj); return
        }
        val mDestroy = cls.methods.firstOrNull { it.name == "destroy" && it.parameterCount == 0 }
        mDestroy?.invoke(obj)
    } catch (_: Throwable) {
        // Ignore
    }
}

/**
 * Small helper to ensure device close even if the underlying version differs.
 */
private inline fun <T : Any> T.useSafely(block: (T) -> Unit) {
    try {
        block(this)
    } finally {
        closeQuietly(this)
    }
}
/* ------------------------- Parts of a page -------------------------- */

/** A part of a rendered PDF page: [bitmap] shows [rect] of the page laid out at the asked width. */
class PdfClip(val rect: Rect, val bitmap: Bitmap)

/**
 * Renders the parts [clips] of page [pageIndex] of the PDF at [path], laid out [targetWidthPx] wide,
 * opening the file once, with MuPDF if [muPdf] or else Android's renderer. Each part is clamped to
 * the page and drawn on white, so it covers whatever is under it. A part comes back null when it
 * misses the page or fails; the list is empty when the page can't be opened. Stops early, leaving
 * the rest null, once [keepGoing] returns false.
 */
@WorkerThread
fun renderPdfClips(
    path: String,
    pageIndex: Int,
    targetWidthPx: Int,
    clips: List<Rect>,
    muPdf: Boolean,
    keepGoing: () -> Boolean = { true },
): List<PdfClip?> {
    val file = File(path)
    if (!file.exists() || targetWidthPx <= 0 || clips.isEmpty()) return emptyList()
    return try {
        if (muPdf) renderClipsMuPdf(file, pageIndex, targetWidthPx, clips, keepGoing)
        else renderClipsAndroid(file, pageIndex, targetWidthPx, clips, keepGoing)
    } catch (oom: OutOfMemoryError) {
        log.e("PDF parts of page $pageIndex: out of memory: ${oom.message}")
        emptyList()
    } catch (e: Exception) {
        log.e("PDF parts of page $pageIndex failed: ${e.message}", e)
        emptyList()
    }
}

private fun renderClipsMuPdf(
    file: File, pageIndex: Int, targetWidthPx: Int, clips: List<Rect>, keepGoing: () -> Boolean,
): List<PdfClip?> {
    if (!keepGoing()) return List(clips.size) { null }
    val doc = Document.openDocument(file.absolutePath)
    try {
        if (pageIndex !in 0 until doc.countPages()) return emptyList()
        val page = doc.loadPage(pageIndex)
        try {
            val bounds = page.bounds
            val pageW = bounds.x1 - bounds.x0
            val pageH = bounds.y1 - bounds.y0
            if (pageW <= 0f || pageH <= 0f) return emptyList()
            val scale = targetWidthPx / pageW
            val fullW = (pageW * scale).roundToInt()
            val fullH = (pageH * scale).roundToInt()
            val sanitizedClips = clips.map { sanitizeClip(it, fullW, fullH) }
            val validCount = sanitizedClips.count { it != null }
            if (validCount == 0 || !keepGoing()) return List(clips.size) { null }
            val content = page.toDisplayList()
            return try {
                MuPdfClipBatch(content, pageIndex, scale, sanitizedClips, keepGoing)
                    .renderAll(validCount)
            } finally {
                closeQuietly(content)
            }
        } finally {
            page.destroy()
        }
    } finally {
        doc.destroy()
    }
}

private class MuPdfClipBatch(
    private val content: DisplayList,
    private val pageIndex: Int,
    private val scale: Float,
    private val clips: List<Rect?>,
    private val keepGoing: () -> Boolean,
) {
    private val parts = arrayOfNulls<PdfClip>(clips.size)
    private val next = AtomicInteger()
    private val aborted = AtomicBoolean(false)

    fun renderAll(validCount: Int): List<PdfClip?> {
        val workerCount = CLIP_THREADS.coerceAtMost(validCount)
        val cookies = List(workerCount) { Cookie() }
        val done = CountDownLatch(workerCount)
        var submitted = 0
        try {
            for (worker in 0 until workerCount) {
                val cookie = cookies[worker]
                clipExecutor.execute {
                    try {
                        runWorker(cookie)
                    } finally {
                        done.countDown()
                    }
                }
                submitted++
            }
        } finally {
            repeat(workerCount - submitted) { done.countDown() }
            if (submitted < workerCount && aborted.compareAndSet(false, true)) {
                cookies.forEach { it.abort() }
            }
            awaitWorkersWithAbort(done, cookies)
            cookies.forEach { it.destroy() }
        }
        return parts.toList()
    }

    private fun runWorker(cookie: Cookie) {
        while (true) {
            val index = next.getAndIncrement()
            if (index >= clips.size || aborted.get() || !keepGoing()) break
            val part = clips[index] ?: continue
            val bitmap = createBitmap(part.width(), part.height()).apply { eraseColor(Color.WHITE) }
            var keep = false
            try {
                val matrix = Matrix(scale, scale).apply { translate(-part.left / scale, -part.top / scale) }
                val scissor = com.artifex.mupdf.fitz.Rect(0f, 0f, part.width().toFloat(), part.height().toFloat())
                AndroidDrawDevice(bitmap).useSafely { dev -> content.run(dev, matrix, scissor, cookie) }
                if (!aborted.get() && keepGoing()) {
                    parts[index] = PdfClip(part, bitmap)
                    keep = true
                }
            } catch (t: Throwable) {
                log.e("PDF part $part of page $pageIndex failed: ${t.message}")
            } finally {
                if (!keep) bitmap.recycle()
            }
        }
    }

    private fun awaitWorkersWithAbort(done: CountDownLatch, cookies: List<Cookie>) {
        var interrupted = false
        while (true) {
            try {
                if (done.await(COOKIE_POLL_MS, TimeUnit.MILLISECONDS)) break
                if (!aborted.get() && !keepGoing() && aborted.compareAndSet(false, true)) {
                    cookies.forEach { it.abort() }
                }
            } catch (_: InterruptedException) {
                interrupted = true
                if (aborted.compareAndSet(false, true)) {
                    cookies.forEach { it.abort() }
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}

private fun renderClipsAndroid(
    file: File, pageIndex: Int, targetWidthPx: Int, clips: List<Rect>, keepGoing: () -> Boolean,
): List<PdfClip?> {
    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
        PdfRenderer(pfd).use { renderer ->
            if (pageIndex !in 0 until renderer.pageCount) return emptyList()
            renderer.openPage(pageIndex).use { page ->
                if (page.width <= 0 || page.height <= 0) return emptyList()
                val scale = targetWidthPx.toFloat() / page.width
                val fullW = (page.width * scale).roundToInt()
                val fullH = (page.height * scale).roundToInt()
                return clips.map { clip ->
                    if (!keepGoing()) return@map null
                    val part = sanitizeClip(clip, fullW, fullH) ?: return@map null
                    val bitmap = createBitmap(part.width(), part.height()).apply { eraseColor(Color.WHITE) }
                    val transform = android.graphics.Matrix().apply {
                        setScale(scale, scale)
                        postTranslate(-part.left.toFloat(), -part.top.toFloat())
                    }
                    page.render(bitmap, null, transform, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    PdfClip(part, bitmap)
                }
            }
        }
    }
}
