package com.ethran.notable.editor.canvas

import com.ethran.notable.editor.PageRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Work queued for a QuickNav scrub (a preview request through its debounce, the scrub's end)
 * belongs to that scrub, and cannot act on the next one.
 */
class QuickNavScrubTest {
    private var threadChecks = 0
    private val scrubs = QuickNavScrubs(checkThread = { threadChecks++ })

    /** Listens for the next preview request; a request sent with nobody listening is dropped. */
    private fun CoroutineScope.nextPreview(
        timeoutMillis: Long = 1000,
    ): Deferred<PreviewRequest?> = async(start = CoroutineStart.UNDISPATCHED) {
        withTimeoutOrNull(timeoutMillis) { scrubs.previews.first() }
    }

    @Test
    fun aPreviewRequestKeepsTheScrubItWasMadeIn() = runBlocking {
        val scrubA = scrubs.start()
        val sent = nextPreview()
        scrubs.requestPreview("page-1")
        scrubs.start() // scrub B starts while A's request waits out the debounce
        val request = sent.await()
        assertEquals(PreviewRequest(scrubA, "page-1"), request)
        assertFalse("A's preview is dropped in B", scrubs.isCurrent(scrubA))
    }

    @Test
    fun aRequestOfTheScrubUnderWayIsShown() = runBlocking {
        val scrub = scrubs.start()
        val sent = nextPreview()
        scrubs.requestPreview("page-1")
        assertEquals(PreviewRequest(scrub, "page-1"), sent.await())
        assertTrue(scrubs.isCurrent(scrub))
    }

    @Test
    fun noRequestWithoutAScrub() = runBlocking {
        scrubs.end(scrubs.start())
        val sent = nextPreview(timeoutMillis = 100)
        scrubs.requestPreview("page-1")
        assertNull(sent.await())
    }

    @Test
    fun onlyTheLastPreviewAskedForInTheScrubUnderWayIsShown() {
        scrubs.start()
        val firstB = checkNotNull(scrubs.requestPreview("page-B"))
        val c = checkNotNull(scrubs.requestPreview("page-C"))
        val secondB = checkNotNull(scrubs.requestPreview("page-B"))
        assertFalse("the finger moved on", scrubs.isLatest(c))
        assertFalse("back on the same page, but a later request", scrubs.isLatest(firstB))
        assertTrue(scrubs.isLatest(secondB))
        scrubs.end(secondB.scrub)
        assertFalse("the scrub is over", scrubs.isLatest(secondB))
    }

    @Test
    fun everyScrubHasItsOwnId() {
        val first = scrubs.start()
        scrubs.end(first)
        val second = scrubs.start()
        assertNotEquals(first, second)
        assertEquals(second, scrubs.active.value)
    }

    @Test
    fun aLateEndOfAnEarlierScrubLeavesTheCurrentOne() {
        val first = scrubs.start()
        val second = scrubs.start()
        scrubs.end(first) // e.g. an abandoned gesture's cleanup, run late
        assertEquals(second, scrubs.active.value)
        scrubs.end(second)
        assertNull(scrubs.active.value)
    }

    // The canvas keeps an ended scrub's preview until its page request is shown, so it must hear
    // of every end, with that request.
    @Test
    fun everyEndIsReported_withThePageRequestMade() = runBlocking {
        val ends = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(1000) { scrubs.ends.take(3).toList() }
        }
        val chosen = PageRequest(1, "page-1")
        val first = scrubs.start()
        scrubs.end(first, chosen)
        scrubs.end(first, PageRequest(2, "page-2")) // a gesture's end callback run twice: ignored
        val second = scrubs.start()
        val third = scrubs.start() // replaces the second, which chose nothing
        scrubs.end(third)
        assertEquals(
            listOf(ScrubEnd(first, chosen), ScrubEnd(second, null), ScrubEnd(third, null)),
            ends.await(),
        )
    }

    @Test
    fun thePreviewStaysForTheChosenPage_onlyIfItShowsThatPage() {
        // Let go on C while it still shows B's preview (C's not drawn yet): it ends at once.
        assertFalse(keepsPreviewUntilShown(chosenPageId = "C", shownPageId = "A", previewPageId = "B"))
        assertTrue(keepsPreviewUntilShown(chosenPageId = "C", shownPageId = "A", previewPageId = "C"))
        // The page shown chosen, or no preview on the surface.
        assertFalse(keepsPreviewUntilShown(chosenPageId = "A", shownPageId = "A", previewPageId = "A"))
        assertFalse(keepsPreviewUntilShown(chosenPageId = "C", shownPageId = "A", previewPageId = null))
    }

    @Test
    fun startingAScrubChecksTheThread() {
        scrubs.start()
        assertEquals(1, threadChecks)
    }
}
