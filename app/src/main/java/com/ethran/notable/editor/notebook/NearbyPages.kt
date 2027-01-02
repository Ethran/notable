package com.ethran.notable.editor.notebook

import android.graphics.Bitmap
import androidx.annotation.MainThread
import com.ethran.notable.editor.PageLease
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.utils.checkMainThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

// A page scrolled near the view for less than this is not loaded: a fast scroll passes many of them.
private val SCROLL_PAST_DELAY = 120.milliseconds

// Zoomed far out, more pages fit on the screen than in memory: the others show as blank paper.
internal const val MAX_PAGES = 12

/**
 * The pages of a strip on the screen and next to it: each is held in memory from when it comes near until it is scrolled
 * away, and loaded meanwhile. Until it is, its preview stands in for it. Main thread only.
 *
 * @param onRead there is more to draw of a page that came near: its preview, or its data.
 */
@MainThread
internal class NearbyPages(
    private val scope: CoroutineScope,
    private val pageLeases: PageLeases,
    private val reader: StripPageReader,
    private val onRead: (pageId: String) -> Unit,
) {
    private class NearbyPage(val lease: PageLease) {
        /** Whether its ink can be drawn. It stays false for a page that couldn't be loaded, until that comes near again. */
        var isLoaded = false

        /** Shows it until it is loaded, if it has one. */
        var preview: Bitmap? = null

        /** Loads it. Once cancelled it changes nothing here any more, as both happen on the main thread. */
        var loadJob: Job? = null
    }

    private val pages = HashMap<String, NearbyPage>()

    // The page at the middle of the view, which is loaded first.
    private val centrePageId = MutableStateFlow<String?>(null)

    // Prepares the ink of the pages that are loaded. One for all of them, as they share the memory.
    private var prepareJob: Job? = null

    /** The pages whose ink can be drawn. */
    val loadedPageIds: Set<String> get() = pages.filterValues { it.isLoaded }.keys

    /** What to draw for the pages that aren't loaded yet, by page. */
    val previews: Map<String, Bitmap> get() = buildMap { for ([pageId, page] in pages) page.preview?.let { put(pageId, it) } }

    /**
     * [view] is what is shown from now on: holds and loads the pages there, those on the screen first, and lets the others
     * go. The view [scrolled] there, or else opened or jumped there, and is going to stay: then with the [previews] read before.
     */
    fun show(view: StripViewport, scrolled: Boolean, previews: Map<String, Bitmap> = emptyMap()) {
        checkMainThread("NearbyPages.show")
        centrePageId.value = view.centrePage.pageId
        val toLoad = view.pagesToLoad(MAX_PAGES)
        val near = toLoad.map { it.pageId }
        (pages.keys - near.toSet()).forEach(::release)
        // A jump can show more of a page than its ink is ready for.
        if (!scrolled) near.filter { pages[it]?.isLoaded == true && !reader.isReady(it, view) }.forEach(::release)
        for (pageId in near) if (pageId !in pages) holdAndLoad(pageId, view, scrolled, previews[pageId])
        for (placed in toLoad) pages[placed.pageId]?.lease?.keepsBackground = view.isOnScreen(placed)
    }

    /** Lets every page go. */
    fun clear() {
        prepareJob?.cancel()
        pages.keys.toList().forEach(::release)
    }

    /** Loads the page for [view], after the one at its middle, so as not to slow that down. */
    private fun holdAndLoad(pageId: String, view: StripViewport, scrolled: Boolean, preview: Bitmap?) {
        val page = NearbyPage(pageLeases.acquire(pageId)).also { pages[pageId] = it }
        // Asked once it is held: until then it may still drop out of memory. Whatever moved the view draws it then.
        page.isLoaded = reader.isReady(pageId, view)
        if (!page.isLoaded) page.preview = preview
        page.loadJob = scope.launch(Dispatchers.IO) {
            reader.checkBackground(pageId)
            // At once, also for a page that is only scrolled past: reading it is quick.
            if (!page.isLoaded && preview == null) reader.readPreview(pageId)?.let {
                withContext(Dispatchers.Main) {
                    page.preview = it
                    onRead(pageId)
                }
            }
            if (scrolled && !reader.isInMemory(pageId)) delay(SCROLL_PAST_DELAY)
            awaitCentrePage(pageId)
            val isNew = !page.isLoaded && reader.load(pageId)
            withContext(Dispatchers.Main) {
                if (isNew) {
                    page.isLoaded = true
                    page.preview = null
                    onRead(pageId)
                }
                prepareAhead()
            }
        }
    }

    /** Returns once the page at the middle of the view is loaded, or is [pageId] itself. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun awaitCentrePage(pageId: String) = withContext(Dispatchers.Main) {
        // The latest one: a scroll goes on meanwhile.
        centrePageId.mapLatest { centreId -> if (centreId != pageId) pages[centreId]?.loadJob?.join() }.first()
    }

    /** Starts over with the pages that are loaded by now, after the loads under way: what is on the screen comes first. */
    private fun prepareAhead() {
        prepareJob?.cancel()
        val loaded = loadedPageIds
        val loads = pages.values.mapNotNull { it.loadJob }
        prepareJob = scope.launch(Dispatchers.Default) {
            loads.joinAll()
            reader.prepareAhead(loaded)
        }
    }

    private fun release(pageId: String) {
        val page = pages.remove(pageId) ?: return
        page.loadJob?.cancel()
        page.lease.close()
    }
}
