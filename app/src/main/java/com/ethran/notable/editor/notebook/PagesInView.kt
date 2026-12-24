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

// A page scrolled near the view for less than this is not read: a fast scroll passes many of them.
internal val PASSING_BY = 120.milliseconds

/**
 * The pages of a strip on the screen and next to it: a lease on each, and its load. Main thread only.
 *
 * @param isLoaded whether a page's strokes and images are in memory.
 * @param load gets a page ready to draw, off the main thread; returns also when that failed.
 * @param onLoaded a page still held was loaded.
 * @param ahead makes later drawings of a loaded page quicker, off the main thread.
 */
@MainThread
internal class PagesInView(
    private val scope: CoroutineScope,
    private val pageLeases: PageLeases,
    private val isLoaded: (pageId: String) -> Boolean,
    private val load: suspend (pageId: String) -> Unit,
    private val onLoaded: (pageId: String) -> Unit,
    private val ahead: suspend (pageId: String) -> Unit,
) {
    private class Held(val lease: PageLease) {
        var work: Job? = null
        var ready = false
    }

    private val held = HashMap<String, Held>()
    private var visible: List<String> = emptyList()

    /** Whether every page on the screen is held and its load has ended, even failed. */
    val allReady: Boolean get() = visible.all { held[it]?.ready == true }

    fun isHeld(pageId: String): Boolean = pageId in held

    /** Whether [pageId] is held and [onLoaded] is still to come. */
    fun isLoading(pageId: String): Boolean = held[pageId]?.ready == false

    /**
     * [visible] are the pages on the screen now. Holds and loads the pages [hold], and lets the others
     * go. One in memory needs no load, unless it is [unfinished]: on the screen, but still to be drawn
     * from its data. The view [scrolled] there, or else opened or jumped there, and is going to stay.
     */
    fun show(visible: List<String>, hold: List<String>, unfinished: Set<String>, scrolled: Boolean) {
        checkMainThread("PagesInView.show")
        this.visible = visible
        for (pageId in hold) if (pageId !in held) hold(pageId, isLoaded(pageId) && pageId !in unfinished, scrolled)
        held.keys.filter { it !in hold }.forEach { letGo(it) }
    }

    /** Lets every page go. */
    fun clear() = show(emptyList(), emptyList(), emptySet(), scrolled = false)

    private fun hold(pageId: String, loaded: Boolean, scrolled: Boolean) {
        val page = Held(pageLeases.acquire(pageId))
        held[pageId] = page
        page.ready = loaded
        page.work = scope.launch(Dispatchers.IO) {
            if (scrolled) delay(PASSING_BY)
            if (!loaded) {
                load(pageId)
                withContext(Dispatchers.Main) {
                    // Let go and perhaps held again meanwhile: then another load is that one's.
                    if (held[pageId] !== page) return@withContext
                    page.ready = true
                    onLoaded(pageId)
                }
            }
            ahead(pageId)
        }
    }

    private fun letGo(pageId: String) {
        val page = held.remove(pageId) ?: return
        page.work?.cancel()
        page.lease.close()
    }
}
