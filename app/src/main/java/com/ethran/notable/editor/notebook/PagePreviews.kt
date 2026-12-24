package com.ethran.notable.editor.notebook

import android.graphics.Bitmap
import androidx.annotation.MainThread
import com.ethran.notable.editor.OpenPage
import com.ethran.notable.utils.checkMainThread
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

// Two at a time: the pages' own loads run meanwhile.
private val reading = Dispatchers.IO.limitedParallelism(2)

/**
 * A page of a strip not drawn from its data, which shows [width] pixels wide. [alone]: it isn't being
 * loaded either, so a preview is all it shows.
 */
internal class UnreadPage(val page: OpenPage, val width: Int, val alone: Boolean)

/**
 * The previews (thumbnails) that stand in for the pages of a strip until they are drawn from their data.
 *
 * @param read reads a page's preview, at least so many pixels wide; null if it has none that shows it as
 * it is. With `wait` it waits for one.
 * @param onRead a page's preview can be drawn now.
 */
internal class PagePreviews(
    private val scope: CoroutineScope,
    private val read: suspend (page: OpenPage, width: Int, wait: Boolean) -> Bitmap?,
    private val onRead: (pageId: String) -> Unit,
) {
    private val log = ShipBook.getLogger("PagePreviews")

    /** Asked for at least [width] pixels wide. It may be stored narrower, or have been read wider. */
    private class Preview(private val width: Int, private val waits: Boolean, var bitmap: Bitmap? = null) {
        var work: Job? = null

        fun isWideEnough(page: UnreadPage) = maxOf(width, bitmap?.width ?: 0) >= page.width

        /** Whether nothing better is to be read for [page]. One begun while it was loading didn't wait. */
        fun isEnough(page: UnreadPage) = isWideEnough(page) && (bitmap != null || waits || !page.alone)
    }

    // Main thread only.
    private val previews = HashMap<String, Preview>()

    @MainThread
    operator fun get(pageId: String): Bitmap? = previews[pageId]?.bitmap

    /** Whether [page] can be drawn as its preview now, as wide as it shows. */
    @MainThread
    operator fun contains(page: UnreadPage): Boolean =
        previews[page.page.pageId]?.let { it.bitmap != null && it.isWideEnough(page) } ?: false

    /**
     * Reads the previews of [pages] that aren't there yet, or not wide enough, and lets those of other
     * pages go. The view [scrolled] to them, or else went there and is going to stay.
     */
    @MainThread
    fun show(pages: List<UnreadPage>, scrolled: Boolean) {
        checkMainThread("PagePreviews.show")
        val shown = pages.mapTo(HashSet()) { it.page.pageId }
        previews.keys.filter { it !in shown }.forEach(::drop)
        for (page in pages) if (previews[page.page.pageId]?.isEnough(page) != true) start(page, scrolled)
    }

    private fun start(page: UnreadPage, scrolled: Boolean) {
        val pageId = page.page.pageId
        val narrower = previews[pageId]
        narrower?.work?.cancel()
        // Drawn until the new one is read.
        val preview = Preview(page.width, waits = page.alone, narrower?.bitmap)
        previews[pageId] = preview
        preview.work = scope.launch(reading) {
            if (scrolled) delay(PASSING_BY)
            val bitmap = tryRead(page, page.alone) ?: return@launch
            withContext(Dispatchers.Main) {
                if (previews[pageId] !== preview) return@withContext
                preview.bitmap?.recycle()
                preview.bitmap = bitmap
                onRead(pageId)
            }
        }
    }

    /** [pageId]'s preview is not needed any more. */
    @MainThread
    fun drop(pageId: String) {
        val preview = previews.remove(pageId) ?: return
        preview.work?.cancel()
        // Only drawn on this thread. At a page's full size it is worth the memory at once.
        preview.bitmap?.recycle()
    }

    /** The previews of [pages] there are, to [put] or to draw by themselves. For any thread. */
    suspend fun readNow(pages: List<UnreadPage>): Map<UnreadPage, Bitmap> = coroutineScope {
        val read = pages.map { async(reading) { it to tryRead(it, wait = false) } }.awaitAll()
        buildMap { for ((page, bitmap) in read) if (bitmap != null) put(page, bitmap) }
    }

    /** Takes in previews from [readNow], for pages about to [show]. */
    @MainThread
    fun put(read: Map<UnreadPage, Bitmap>) {
        for ((page, bitmap) in read) {
            drop(page.page.pageId)
            previews[page.page.pageId] = Preview(page.width, waits = false, bitmap)
        }
    }

    private suspend fun tryRead(page: UnreadPage, wait: Boolean): Bitmap? =
        try {
            read(page.page, page.width, wait)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The page shows as blank paper until it is loaded.
            log.e("Reading the preview of page ${page.page.pageId} failed", e)
            null
        }
}
