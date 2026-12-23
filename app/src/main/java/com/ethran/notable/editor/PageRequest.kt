package com.ethran.notable.editor

import java.util.concurrent.atomic.AtomicLong

/**
 * A page change asked for. [number] orders requests as they were made, before their page is known
 * (Next looks its page up first); it goes with the request from where it is made to the frame
 * that shows its page ([PageView.shownRequests]).
 *
 * With [inFocus] the view already shows the page, and made the request for the rest of the editor
 * to follow ([PageView.focusOn]). It has the number of the last request shown, so that one the user
 * made meanwhile still comes after it.
 */
data class PageRequest(val number: Long, val pageId: String, val inFocus: Boolean = false) {
    companion object {
        private val numbers = AtomicLong()

        /** The number of a request made now: greater than that of every request made before. */
        fun nextNumber(): Long = numbers.incrementAndGet()

        /** A request for [pageId], made now. */
        fun to(pageId: String) = PageRequest(nextNumber(), pageId)
    }
}
