package com.ethran.notable.editor.notebook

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

// A page scrolled near the view for less than this is not loaded: a fast scroll passes many of them.
private val SCROLL_PAST_DELAY = 120.milliseconds

// Zoomed far out, more pages fit on the screen than in memory: the others show as blank paper.
private const val MAX_PAGES = 12

/** Gets the pages of a strip ready to draw. The suspending functions are called off the main thread. */
internal interface PageReader {
    /** Whether the page's strokes and images are in memory. */
    fun isLoaded(pageId: String): Boolean

    /** Loads the page, and gets what shows of it ready to draw. Returns false if it couldn't be loaded. */
    suspend fun load(pageId: String): Boolean

    /** Gets all of the loaded pages [pageIds] ready, the nearest to the view first, so that a scroll is quick. */
    suspend fun prepareAhead(pageIds: Set<String>)
}

/**
 * The pages of a strip on the screen and next to it: each is held in memory from when it comes near until it is scrolled
 * away, and loaded meanwhile. Main thread only.
 *
 * @param onLoaded a page was loaded after it came near, and has to be drawn.
 */
@MainThread
internal class NearbyPages(
    private val scope: CoroutineScope,
    private val pageLeases: PageLeases,
    private val reader: PageReader,
    private val onLoaded: (pageId: String) -> Unit,
) {
    private class NearbyPage(val lease: PageLease) {
        /** Whether it can be drawn. It stays false for a page that couldn't be loaded, until that comes near again. */
        var isLoaded = false

        /** Loads it. Once cancelled it changes nothing here any more, as both happen on the main thread. */
        var loadJob: Job? = null
    }

    private val pages = HashMap<String, NearbyPage>()

    // Prepares the ink of the pages that are loaded. One for all of them, as they share the memory.
    private var prepareJob: Job? = null

    /** The pages that can be drawn. */
    val loadedPageIds: Set<String> get() = pages.filterValues { it.isLoaded }.keys

    /**
     * [view] is what is shown from now on: holds and loads the pages there, those on the screen first, and lets the others
     * go. The view [scrolled] there, or else opened or jumped there, and is going to stay.
     */
    fun show(view: StripViewport, scrolled: Boolean) {
        checkMainThread("NearbyPages.show")
        // Page commands need the data of the one in focus, wherever it is.
        val near = (listOf(view.focus) + view.visiblePages() + view.pagesToDraw()).map { it.pageId }.distinct().take(MAX_PAGES)
        (pages.keys - near.toSet()).forEach(::release)
        for (pageId in near) if (pageId !in pages) holdAndLoad(pageId, scrolled)
    }

    /** Lets every page go. */
    fun clear() {
        prepareJob?.cancel()
        pages.keys.toList().forEach(::release)
    }

    private fun holdAndLoad(pageId: String, scrolled: Boolean) {
        val page = NearbyPage(pageLeases.acquire(pageId)).also { pages[pageId] = it }
        // Asked once it is held: until then it may still drop out of memory. Whatever moved the view draws it then.
        page.isLoaded = reader.isLoaded(pageId)
        page.loadJob = scope.launch(Dispatchers.IO) {
            if (scrolled) delay(SCROLL_PAST_DELAY)
            val isNew = !page.isLoaded && reader.load(pageId)
            withContext(Dispatchers.Main) {
                if (isNew) {
                    page.isLoaded = true
                    onLoaded(pageId)
                }
                prepareAhead()
            }
        }
    }

    /** Starts over with the pages that are loaded by now. */
    private fun prepareAhead() {
        prepareJob?.cancel()
        val loaded = loadedPageIds
        prepareJob = scope.launch(Dispatchers.Default) { reader.prepareAhead(loaded) }
    }

    private fun release(pageId: String) {
        val page = pages.remove(pageId) ?: return
        page.loadJob?.cancel()
        page.lease.close()
    }
}
