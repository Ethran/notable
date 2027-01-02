package com.ethran.notable.editor.notebook

import android.graphics.Bitmap
import androidx.annotation.MainThread
import com.ethran.notable.editor.PageLease
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.utils.checkMainThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

// A page scrolled near the view for less than this is not loaded, nor is a preview made of it: a fast scroll passes
// many of them. A preview it has already is read at once, so that the page doesn't pass blank.
private val SCROLL_PAST_DELAY = 120.milliseconds

/** Reads what there is to draw of a page. The suspending functions are called off the main thread, or leave it. */
internal interface PageReader {
    /** Whether the page's strokes and images are in memory. */
    fun isLoaded(pageId: String): Boolean

    /** Whether it has strokes or images that aren't saved yet. */
    fun isEdited(pageId: String): Boolean

    /** Gets the page ready to draw. Returns also when that failed. */
    suspend fun load(pageId: String)

    /**
     * Reads the images of the loaded pages [pageIds] and records their strokes, the nearest to the view first, so
     * that a scroll is quick.
     */
    suspend fun prepareAhead(pageIds: Set<String>)

    /**
     * The page's preview, at least [width] pixels wide if it is stored so, or null if it has none that shows it as
     * it is now. With [wait] it waits for that one.
     */
    suspend fun readPreview(pageId: String, width: Int, wait: Boolean): Bitmap?
}

/**
 * The pages of a strip on the screen and next to it, and what there is to draw of each: its data once it is
 * loaded, and its preview (thumbnail) until then. Of the pages that come near in an overview
 * ([StripViewport.isOverview]) only the preview is read, but for those edited and not saved yet: their previews
 * are out of date. Main thread only.
 *
 * @param onRead there is more to draw of a page: its preview, or its data.
 */
@MainThread
internal class NearbyPages(
    private val scope: CoroutineScope,
    private val pageLeases: PageLeases,
    private val reader: PageReader,
    private val onRead: (pageId: String) -> Unit,
) {
    /** What there is to draw of a page at one moment: see [drawOnOtherThread]. */
    class PageState(val isHeld: Boolean, val isReady: Boolean, val preview: Bitmap?)

    /** A page near the view. A preview of it is read [width] pixels wide. */
    private inner class NearbyPage(val width: Int) {
        /** Null while only its preview is read. */
        var lease: PageLease? = null

        /** Whether its load has ended, even failed: it is drawn from its data, and has no preview. */
        var ready = false

        var preview: Bitmap? = null
            private set

        /** Reads it. Once cancelled it changes nothing here any more, as both happen on the main thread. */
        var readJob: Job? = null

        fun show(read: Bitmap) {
            if (ready) return read.recycle()
            dropPreview()
            preview = read
        }

        // At a page's full size a preview is worth the memory at once.
        fun dropPreview() {
            preview?.let { if (isDrawnOnOtherThread) droppedMeanwhile += it else it.recycle() }
            preview = null
        }
    }

    // Another thread draws the pages now. The previews dropped since are freed after it, as it may still draw them.
    private var isDrawnOnOtherThread = false
    private val droppedMeanwhile = mutableListOf<Bitmap>()

    // The pages on the screen and next to it.
    private val nearbyPages = HashMap<String, NearbyPage>()

    // Prepares the ink of the pages that are ready. One for all of them, as they share the memory.
    private var prepareJob: Job? = null

    fun isHeld(pageId: String): Boolean = nearbyPages[pageId]?.lease != null

    /** Whether [pageId] is held, and its load has ended. */
    fun isReady(pageId: String): Boolean = nearbyPages[pageId]?.ready == true

    /** The pages whose ink can be drawn: held, and their loads have ended. */
    val readyPageIds: Set<String> get() = nearbyPages.filterValues { it.ready }.keys

    /** Whether every page that [view] shows takes edits. In an overview they are too small to. */
    fun allReady(view: StripViewport): Boolean = !view.isOverview && view.pagesBetween().all { isReady(it.pageId) }

    /** What stands in for [pageId] until it is ready, or null if that isn't read yet. */
    fun previewOf(pageId: String): Bitmap? = nearbyPages[pageId]?.preview

    /** Calls [draw] with the pages as they are now, to draw them on another thread. One draw at a time. */
    suspend fun <T> drawOnOtherThread(draw: suspend (pages: Map<String, PageState>) -> T): T {
        checkMainThread("NearbyPages.drawOnOtherThread")
        isDrawnOnOtherThread = true
        try {
            return draw(nearbyPages.mapValues { [_, page] -> PageState(page.lease != null, page.ready, page.preview) })
        } finally {
            isDrawnOnOtherThread = false
            droppedMeanwhile.forEach { it.recycle() }
            droppedMeanwhile.clear()
        }
    }

    /**
     * [view] is what is shown from now on: what isn't yet is read of the pages there, and the other pages are
     * let go. The view [scrolled] there, or else opened or jumped there, and is going to stay.
     */
    fun show(view: StripViewport, scrolled: Boolean) {
        checkMainThread("NearbyPages.show")
        // Those on the screen are read first. Page commands need the data of the one in focus, wherever it is.
        val pages = (view.pagesBetween() + view.pagesWithContentBetween() + view.focus).distinct()
        (nearbyPages.keys - pages.mapTo(HashSet()) { it.pageId }).forEach(::release)
        for (page in pages) {
            val known = nearbyPages[page.pageId]
            if (known?.lease != null) continue
            val shown = known ?: NearbyPage(view.previewWidth(page)).also { nearbyPages[page.pageId] = it }
            // A new page in memory needs no load: whatever moved the view draws it. One that was here before, as
            // its preview or blank, is only drawn again once it is read.
            if (!view.isOverview || page == view.focus || reader.isEdited(page.pageId))
                holdAndLoad(page.pageId, shown, isNew = known == null, scrolled)
            else if (known == null) shown.readJob = scope.launch {
                if (scrolled) {
                    if (showPreview(page.pageId, shown, wait = false)) return@launch
                    delay(SCROLL_PAST_DELAY)
                }
                val _ = showPreview(page.pageId, shown, wait = true)
            }
        }
    }

    /** Takes in previews [read] before their pages are shown. */
    fun showPreviews(read: Map<String, Bitmap>) {
        for ([pageId, preview] in read) nearbyPages.getOrPut(pageId) { NearbyPage(preview.width) }.show(preview)
    }

    /** Lets every page go. */
    fun clear() {
        prepareJob?.cancel()
        nearbyPages.keys.toList().forEach(::release)
    }

    private fun holdAndLoad(pageId: String, page: NearbyPage, isNew: Boolean, scrolled: Boolean) {
        page.readJob?.cancel()
        page.lease = pageLeases.acquire(pageId)
        // Asked once it is held: until then it may still drop out of memory.
        val loaded = isNew && reader.isLoaded(pageId)
        page.ready = loaded
        val hasNoPreview = page.preview == null
        page.readJob = scope.launch(Dispatchers.IO) {
            val preview = if (!loaded && hasNoPreview) launch { val _ = showPreview(pageId, page, wait = false) } else null
            if (scrolled) delay(SCROLL_PAST_DELAY)
            if (!loaded) {
                reader.load(pageId)
                preview?.cancel()
                withContext(Dispatchers.Main) {
                    page.ready = true
                    page.dropPreview()
                    onRead(pageId)
                }
            }
            withContext(Dispatchers.Main) { prepareAhead() }
        }
    }

    /** Starts over with the pages that are ready by now. */
    private fun prepareAhead() {
        prepareJob?.cancel()
        val ready = readyPageIds
        prepareJob = scope.launch(Dispatchers.Default) { reader.prepareAhead(ready) }
    }

    /** Shows the preview of [pageId] once it is read ([PageReader.readPreview]). Returns whether there is one. */
    private suspend fun showPreview(pageId: String, page: NearbyPage, wait: Boolean): Boolean {
        val preview = reader.readPreview(pageId, page.width, wait) ?: return false
        withContext(Dispatchers.Main) {
            page.show(preview)
            onRead(pageId)
        }
        return true
    }

    private fun release(pageId: String) {
        val page = nearbyPages.remove(pageId) ?: return
        page.readJob?.cancel()
        page.lease?.close()
        page.dropPreview()
    }
}
