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

    private class Preview(val waits: Boolean, var bitmap: Bitmap? = null) {
        var work: Job? = null
    }

    // Main thread only.
    private val previews = HashMap<String, Preview>()

    @MainThread
    operator fun get(pageId: String): Bitmap? = previews[pageId]?.bitmap

    /**
     * Reads the previews of [pages] that aren't there yet, and lets those of other pages go. The view
     * [scrolled] to them, or else went there and is going to stay.
     */
    @MainThread
    fun show(pages: List<UnreadPage>, scrolled: Boolean) {
        checkMainThread("PagePreviews.show")
        val shown = pages.mapTo(HashSet()) { it.page.pageId }
        previews.keys.filter { it !in shown }.forEach(::drop)
        for (page in pages) {
            val there = previews[page.page.pageId]
            // One begun while its page was loading didn't wait for a preview to be made.
            val isEnough = there != null && (there.bitmap != null || there.waits || !page.alone)
            if (!isEnough) start(page, scrolled)
        }
    }

    private fun start(page: UnreadPage, scrolled: Boolean) {
        val pageId = page.page.pageId
        drop(pageId)
        val preview = Preview(waits = page.alone)
        previews[pageId] = preview
        preview.work = scope.launch(reading) {
            if (scrolled) delay(PASSING_BY)
            val bitmap = tryRead(page, page.alone) ?: return@launch
            withContext(Dispatchers.Main) {
                if (previews[pageId] !== preview) return@withContext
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
    suspend fun readNow(pages: List<UnreadPage>): Map<String, Bitmap> = coroutineScope {
        val read = pages.map { async(reading) { it.page.pageId to tryRead(it, wait = false) } }.awaitAll()
        buildMap { for ((pageId, bitmap) in read) if (bitmap != null) put(pageId, bitmap) }
    }

    /** Takes in previews from [readNow], for pages about to [show]. */
    @MainThread
    fun put(read: Map<String, Bitmap>) {
        for ((pageId, bitmap) in read) {
            drop(pageId)
            previews[pageId] = Preview(waits = false, bitmap)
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
