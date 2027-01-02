package com.ethran.notable.editor

import com.ethran.notable.data.PageDataManager
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pages the editor's views show. A view takes a [PageLease] on each page it shows and closes it
 * when it stops showing the page. [PageDataManager] holds a page while any lease on it is open, so
 * views showing the same page never release it for each other. The same goes for the page's background
 * ([PageLease.keepsBackground]).
 */
@Singleton
class PageLeases @Inject constructor(private val pageDataManager: PageDataManager) {
    // Open leases per page. Holding and releasing happen under this lock too, so they follow the
    // counts in order.
    private val counts = HashMap<String, Int>()

    // Those of them that keep the page's background.
    private val backgroundCounts = HashMap<String, Int>()

    /** Leases [pageId]; doesn't load the page. */
    fun acquire(pageId: String): PageLease {
        synchronized(counts) {
            val count = counts[pageId] ?: 0
            counts[pageId] = count + 1
            if (count == 0) pageDataManager.hold(pageId)
            keepBackground(pageId, true)
        }
        return PageLease(pageId, ::keepBackground, ::release)
    }

    private fun keepBackground(pageId: String, keeps: Boolean): Unit = synchronized(counts) {
        val before = backgroundCounts[pageId] ?: 0
        val now = if (keeps) before + 1 else before - 1
        backgroundCounts[pageId] = now
        if ((before > 0) != (now > 0)) pageDataManager.keepBackground(pageId, now > 0)
    }

    private fun release(pageId: String) {
        synchronized(counts) {
            val count = counts[pageId] ?: return
            if (count > 1) counts[pageId] = count - 1
            else {
                counts.remove(pageId)
                backgroundCounts.remove(pageId)
                pageDataManager.release(pageId)
            }
        }
    }
}

/** A lease on [pageId] taken with [PageLeases.acquire], released by [close]. Closing it again does nothing. */
class PageLease internal constructor(
    val pageId: String,
    private val keepBackground: (pageId: String, keeps: Boolean) -> Unit,
    private val release: (pageId: String) -> Unit,
) : Closeable {
    private val closed = AtomicBoolean(false)

    /** Whether the page's background stays in memory too. Not needed while the page is next to the screen. Set by the lease's owner, until [close]. */
    var keepsBackground = true
        set(value) {
            if (value != field) keepBackground(pageId, value)
            field = value
        }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        keepsBackground = false
        release(pageId)
    }
}
