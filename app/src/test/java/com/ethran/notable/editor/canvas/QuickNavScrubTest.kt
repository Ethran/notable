package com.ethran.notable.editor.canvas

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

    // The canvas keeps an ended scrub's preview until the page it chose is shown, so it must hear
    // of every end, with that page.
    @Test
    fun everyEndIsReported_withThePageChosen() = runBlocking {
        val ends = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(1000) { scrubs.ends.take(3).toList() }
        }
        val first = scrubs.start()
        scrubs.end(first, chosenPageId = "page-1")
        scrubs.end(first, chosenPageId = "page-2") // a gesture's end callback run twice: ignored
        val second = scrubs.start()
        val third = scrubs.start() // replaces the second, which chose nothing
        scrubs.end(third)
        assertEquals(
            listOf(ScrubEnd(first, "page-1"), ScrubEnd(second, null), ScrubEnd(third, null)),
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
    fun theHandOverEnds_whenTheChosenPageIsShown() {
        val handOver = HandOver("C", requestedAtStart = "B")
        // B, asked for before C, opens first: not the end.
        assertFalse(handOver.isOver(openPageId = "B", requestedPageId = "B"))
        assertFalse(handOver.isOver(openPageId = "B", requestedPageId = "C"))
        assertTrue(handOver.isOver(openPageId = "C", requestedPageId = "C"))
    }

    @Test
    fun theHandOverEnds_whenALaterPageReplacesTheChosenOne() {
        val handOver = HandOver("C", requestedAtStart = "A")
        assertFalse(handOver.isOver(openPageId = "A", requestedPageId = "C"))
        assertTrue(handOver.asked)
        // D asked for in its place: C won't open.
        assertTrue(handOver.isOver(openPageId = "A", requestedPageId = "D"))
    }

    @Test
    fun theHandOverWaits_whileTheChosenPageIsNotAskedForYet() {
        val handOver = HandOver("C", requestedAtStart = "B")
        // An earlier request still running: C is asked for only after it.
        assertFalse(handOver.isOver(openPageId = "A", requestedPageId = "B"))
        assertFalse(handOver.asked)
    }

    @Test
    fun theHandOverEnds_whenALaterPageReplacesTheChosenOneUnseen() {
        val handOver = HandOver("C", requestedAtStart = "A")
        // C asked for and replaced by D before the observer saw C (the page asked for is a state).
        assertTrue(handOver.isOver(openPageId = "A", requestedPageId = "D"))
        assertFalse(handOver.asked)
    }

    @Test
    fun startingAScrubChecksTheThread() {
        scrubs.start()
        assertEquals(1, threadChecks)
    }
}
