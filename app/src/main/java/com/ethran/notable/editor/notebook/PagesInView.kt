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
private val PASSING_BY = 120.milliseconds

/**
 * The pages of a strip on the screen and next to it: a lease on each, and its load. Main thread only.
 *
 * @param isLoaded whether a page's strokes and images are in memory.
 * @param load gets a page ready to draw, off the main thread; returns also when that failed.
 * @param onLoaded a page still held was loaded.
 */
@MainThread
internal class PagesInView(
    private val scope: CoroutineScope,
    private val pageLeases: PageLeases,
    private val isLoaded: (pageId: String) -> Boolean,
    private val load: suspend (pageId: String) -> Unit,
    private val onLoaded: (pageId: String) -> Unit,
) {
    private class Held(val lease: PageLease) {
        var loading: Job? = null
        var ready = false
    }

    private val held = HashMap<String, Held>()
    private var visible: List<String> = emptyList()

    /** Whether every page on the screen is held and its load has ended, even failed. */
    val allReady: Boolean get() = visible.all { held[it]?.ready == true }

    fun isHeld(pageId: String): Boolean = pageId in held

    /**
     * [visible] are the pages on the screen now. Holds and loads the pages [hold], and lets the others
     * go. The view [scrolled] there, or else opened or jumped there, and is going to stay.
     */
    fun show(visible: List<String>, hold: List<String>, scrolled: Boolean) {
        checkMainThread("PagesInView.show")
        this.visible = visible
        for (pageId in hold) if (pageId !in held) hold(pageId, scrolled)
        held.keys.filter { it !in hold }.forEach { letGo(it) }
    }

    /** Lets every page go. */
    fun clear() = show(emptyList(), emptyList(), scrolled = false)

    private fun hold(pageId: String, scrolled: Boolean) {
        val page = Held(pageLeases.acquire(pageId))
        held[pageId] = page
        if (isLoaded(pageId)) {
            page.ready = true
            return
        }
        page.loading = scope.launch(Dispatchers.IO) {
            if (scrolled) delay(PASSING_BY)
            load(pageId)
            withContext(Dispatchers.Main) {
                // Let go and perhaps held again meanwhile: then another load is that one's.
                if (held[pageId] !== page) return@withContext
                page.ready = true
                onLoaded(pageId)
            }
        }
    }

    private fun letGo(pageId: String) {
        val page = held.remove(pageId) ?: return
        page.loading?.cancel()
        page.lease.close()
    }
}
