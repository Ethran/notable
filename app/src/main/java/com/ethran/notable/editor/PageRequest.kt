package com.ethran.notable.editor

import java.util.concurrent.atomic.AtomicLong

/**
 * Why a page is asked for. In a notebook's strip that says which view of the page is shown. [setsView]: it
 * goes to that view even if the page has the focus already, which may show anywhere on the screen.
 */
enum class PageMove(val setsView: Boolean = false) {
    /** The page before or after, or a new one: from its top, at the zoom there is. */
    TURN,

    /** A page picked in QuickNav: from its top, fitted to the view ([PageView.firstBitmap]). */
    PICK(setsView = true),

    /** Back to the page QuickNav was opened on, as it was then. */
    RETURN(setsView = true),

    /** The view moved the focus there itself ([PageView.focusCentrePage]), and the rest of the editor follows. */
    FOCUS,

    /** Nowhere, as only the pages around changed ([PageView.followNotebook]); there if the page in focus is gone. */
    STAY,
}

/**
 * A page change asked for. [number] orders requests as they were made, before their page is known
 * (Next looks its page up first); it goes with the request from where it is made to the frame
 * that shows its page ([PageView.shownRequests]).
 *
 * One for a [PageMove.FOCUS] has the number of the last request shown, so that one the user made
 * meanwhile still comes after it.
 */
data class PageRequest(val number: Long, val pageId: String, val move: PageMove = PageMove.TURN) {
    companion object {
        private val numbers = AtomicLong()

        /** The number of a request made now: greater than that of every request made before. */
        fun nextNumber(): Long = numbers.incrementAndGet()

        /** A request for [pageId], made now. */
        fun to(pageId: String, move: PageMove = PageMove.TURN) = PageRequest(nextNumber(), pageId, move)
    }
}
