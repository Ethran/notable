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

// A page scrolled near the view for less than this is not read: a fast scroll passes many of them.
private val PASSING_BY = 120.milliseconds

/**
 * The pages of a strip on the screen and next to it, and what there is to draw of each: its data once it is
 * loaded, and its preview (thumbnail) until then. Of the pages that come near in an overview
 * ([StripViewport.isOverview]) only the preview is read, but for those edited and not saved yet: their previews
 * are out of date. Main thread only.
 *
 * @param isLoaded whether a page's strokes and images are in memory.
 * @param isEdited whether it has strokes or images that aren't saved yet.
 * @param load gets a page ready to draw, off the main thread; returns also when that failed.
 * @param readPreview reads a page's preview, at least so many pixels wide, or null if it has none that shows
 * it as it is now. With `wait` it waits for that one.
 * @param onRead there is more to draw of a page: its preview, or its data.
 * @param ahead makes later drawings of a loaded page quicker, off the main thread.
 */
@MainThread
internal class NearbyPages(
    private val scope: CoroutineScope,
    private val pageLeases: PageLeases,
    private val isLoaded: (pageId: String) -> Boolean,
    private val isEdited: (pageId: String) -> Boolean,
    private val load: suspend (pageId: String) -> Unit,
    private val readPreview: suspend (pageId: String, width: Int, wait: Boolean) -> Bitmap?,
    private val onRead: (pageId: String) -> Unit,
    private val ahead: suspend (pageId: String) -> Unit,
) {
    /** A page near the view. A preview of it is read [width] pixels wide. */
    private class Near(val width: Int) {
        /** Null while only its preview is read. */
        var lease: PageLease? = null

        /** Whether its load has ended, even failed: it is drawn from its data, and has no preview. */
        var ready = false

        var preview: Bitmap? = null
            private set

        /** Reads it. Once cancelled it changes nothing here any more, as both happen on the main thread. */
        var work: Job? = null

        fun show(read: Bitmap) {
            if (ready) return read.recycle()
            preview?.recycle()
            preview = read
        }

        // Only drawn on this thread. At a page's full size a preview is worth the memory at once.
        fun dropPreview() {
            preview?.recycle()
            preview = null
        }
    }

    private val near = HashMap<String, Near>()
    private var view: StripViewport? = null

    /** Whether every page on the screen takes edits. In an overview they are too small to. */
    val allReady: Boolean get() = view?.run { !isOverview && pagesBetween().all { isReady(it.pageId) } } == true

    /** The pages on the screen and next to it. */
    val pageIds: Set<String> get() = near.keys.toSet()

    fun isHeld(pageId: String): Boolean = near[pageId]?.lease != null

    /** Whether [pageId] is held, and its load has ended. */
    fun isReady(pageId: String): Boolean = near[pageId]?.ready == true

    /** What stands in for [pageId] until it is ready, or null if that isn't read yet. */
    fun previewOf(pageId: String): Bitmap? = near[pageId]?.preview

    /**
     * [view] is what is shown from now on: what isn't yet is read of the pages there, and the other pages are
     * let go. The view [scrolled] there, or else opened or jumped there, and is going to stay.
     */
    fun show(view: StripViewport, scrolled: Boolean) {
        checkMainThread("NearbyPages.show")
        this.view = view
        // Those on the screen are read first. Page commands need the data of the one in focus, wherever it is.
        val pages = (view.pagesBetween() + view.pagesReaching() + view.focus).distinct()
        (near.keys - pages.mapTo(HashSet()) { it.pageId }).forEach(::letGo)
        for (page in pages) {
            val known = near[page.pageId]
            if (known?.lease != null) continue
            val shown = known ?: Near(view.previewWidth(page)).also { near[page.pageId] = it }
            // A new page in memory needs no load: whatever moved the view draws it. One that was here before, as
            // its preview or blank, is only drawn again once it is read.
            if (!view.isOverview || page == view.focus || isEdited(page.pageId))
                hold(page.pageId, shown, loaded = known == null && isLoaded(page.pageId), scrolled)
            else if (known == null) shown.work = scope.launch {
                if (scrolled) delay(PASSING_BY)
                showPreview(page.pageId, shown, wait = true)
            }
        }
    }

    /** Takes in previews [read] before their pages are shown. */
    fun put(read: Map<String, Bitmap>) {
        for ((pageId, preview) in read) near.getOrPut(pageId) { Near(preview.width) }.show(preview)
    }

    /** Lets every page go. */
    fun clear() {
        near.keys.toList().forEach(::letGo)
        view = null
    }

    private fun hold(pageId: String, page: Near, loaded: Boolean, scrolled: Boolean) {
        page.work?.cancel()
        page.lease = pageLeases.acquire(pageId)
        page.ready = loaded
        val blank = page.preview == null
        page.work = scope.launch(Dispatchers.IO) {
            if (scrolled) delay(PASSING_BY)
            if (!loaded) {
                val preview = if (blank) launch { showPreview(pageId, page, wait = false) } else null
                load(pageId)
                preview?.cancel()
                withContext(Dispatchers.Main) {
                    page.ready = true
                    page.dropPreview()
                    onRead(pageId)
                }
            }
            ahead(pageId)
        }
    }

    private suspend fun showPreview(pageId: String, page: Near, wait: Boolean) {
        val preview = readPreview(pageId, page.width, wait) ?: return
        withContext(Dispatchers.Main) {
            page.show(preview)
            onRead(pageId)
        }
    }

    private fun letGo(pageId: String) {
        val page = near.remove(pageId) ?: return
        page.work?.cancel()
        page.lease?.close()
        page.dropPreview()
    }
}
