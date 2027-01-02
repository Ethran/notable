package com.ethran.notable.editor

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.testing.A4_SHEET
import com.ethran.notable.testing.SLIDE_SHEET
import com.ethran.notable.testing.TestNotebook
import com.ethran.notable.testing.inNotebook
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

/**
 * QuickNav, a sync or a PDF that grows changes the pages of a notebook while the editor shows them as a strip: it follows,
 * and no ink goes to a page that is gone.
 */
@RunWith(AndroidJUnit4::class)
class ChangedNotebookTest {

    /** A first sync lists every page before it brings them one by one. */
    @Test(timeout = 60_000)
    fun pagesBroughtByASync_joinTheStrip() = inNotebook(List(6) { A4_SHEET }) {
        val bring = withhold("p1", "p4", "p5")
        storeInkOn("p0", "p2", "p3")
        open()
        assertTrue("a strip of the pages there are", view.showsStrip && view.shows("p3"))
        assertFalse("without those to come", view.shows("p1") || view.shows("p5"))
        model.changePage("p4")
        until("one that isn't here is shown by itself") { view.currentPageId == "p4" && !view.showsStrip }
        turnTo("p0")
        assertTrue("a strip again", view.showsStrip)

        val showing = view.currentShowing
        bring("p5")
        until("the last one joins") { view.shows("p5") }
        check("the last one is here")
        assertEquals("a stroke begun before still counts", showing, view.currentShowing)
        val at = view.currentPageId to view.viewport.value
        bring("p1")
        until("one between the others joins") { view.shows("p1") }
        check("one between the others is here")
        assertEquals("the view stays where it is", at, view.currentPageId to view.viewport.value)
        bring("p4")
        turnTo("p4")
        assertTrue("turned to as it came", view.showsStrip && view.shows("p4"))
    }

    @Test(timeout = 60_000)
    fun pagesDeletedAndAdded() = inNotebook(List(9) { A4_SHEET }, settings = { it.copy(writeBesideSheet = true) }) {
        for (page in pages) store(stroke(page, 200 to 1300, 300 to 1320, id = "on $page"))
        open("p1")
        scroll(-800) // the break to p2 is 600 down
        suspend fun changed(what: String, page: String, isGone: Boolean = true, change: MutableList<String>.() -> Unit) {
            changePages(change)
            until("$what: it follows") { view.shows(page) != isGone }
            check(what)
        }

        // A stroke moved from p3 to p1, whose page is deleted then: undone, it would have nowhere to go.
        scroll(-1440)
        assertEquals(setOf("on p3"), select(on("p3", 150, 1250, 350, 1350)))
        putDown(y = -2 * 1400 - 100)
        assertEquals("moved two pages up", listOf(2, 0), listOf("p1", "p3").map { strokesOn(it).size })
        scroll(1440)
        focusOn("p1")
        val at = view.currentPageId to view.viewport.value
        changed("the pages below deleted", "p3") { removeAll(listOf("p2", "p3")) }
        assertEquals("the view stays", at, view.currentPageId to view.viewport.value)
        undo()
        suspend fun saved(page: String) = savedIdsByPage()[page].orEmpty().size
        assertEquals("the move isn't undone", 2, saved("p1"))

        // What is put down goes to the page that is there now.
        assertEquals("both strokes", 2, select(on("p1", 150, 1150, 350, 1350)).size)
        putDown(y = 400)
        assertEquals("on the page below", 3, saved("p4"))
        undo()
        assertEquals("and back", 2, saved("p1"))

        changed("a page added", "new", isGone = false) { add(indexOf("p4"), "new") }
        assertEquals("the view stays", at, view.currentPageId to view.viewport.value)
        changed("the page in focus deleted", "p1") { remove("p1") }
        assertEquals("the one that took its place is", "new", view.currentPageId)
        turnTo("p8")
        changed("the last page deleted", "p8") { remove("p8") }
        assertEquals("the one before it is", "p7", view.currentPageId)

        // "Next" at the end adds a page and asks for it: shown once, not once for each.
        val showing = view.currentShowing
        changePages { add("p9") }
        model.changePage("p9")
        check("on a new page")
        delay(700.milliseconds)
        assertEquals("shown once", showing + 1, view.currentShowing)
        changed("one page left", "p7") { retainAll(listOf("p9")) }
        assertEquals("the one there is", "p9" to true, view.currentPageId to view.showsStrip)
    }

    @Test(timeout = 60_000)
    fun pagesAddedAtTheEnd_interruptNothing() = inNotebook(List(3) { A4_SHEET }, settings = { it.copy(writeBesideSheet = true) }) {
        store(stroke("p0", 200 to 300, 400 to 360, id = "a"))
        open()
        assertEquals(setOf("a"), select(on("p0", 150, 250, 450, 400)))
        moveSelection(y = 300)
        val showing = view.currentShowing
        delay(100.milliseconds) // the selection is posted
        coroutineScope {
            val posts = AtomicInteger()
            val counting = launch(start = CoroutineStart.UNDISPATCHED) { CanvasEventBus.refreshUi.collect { posts.incrementAndGet() } }
            changePages { addAll(listOf("p3", "p4")) }
            until("they join the strip") { view.shows("p4") }
            delay(100.milliseconds)
            assertEquals("a stroke begun before still counts", showing to true, view.currentShowing to view.pageReady)
            assertEquals("no post, which would turn the pen off", 0, posts.get())
            counting.cancel()
        }
        until("the toolbar counts them") { model.toolbarState.value.pageNumberInfo == "1/5" }
        tower.dropSelection()
        assertEquals("the selection was still held", setOf("p0" to 600), starts())

        turnTo("p4")
        scroll(-600)
        changePages { add("p5") }
        until("one more comes where the strip ended") { view.shows("p5") }
        check("it shows at once")
        val at = view.currentPageId to view.viewport.value
        changePages { add(1, "between") }
        until("one between the others") { view.shows("between") }
        check("they moved down")
        assertEquals("the view stays with its page", at, view.currentPageId to view.viewport.value)
    }

    /** What it writes there would be lost. */
    @Test(timeout = 60_000)
    fun noPen_whereThePageIsGone() {
        suspend fun TestNotebook.isClosed(what: String) {
            until("$what: shown by itself") { !view.showsStrip }
            delay(150.milliseconds)
            assertFalse("$what: the pen", view.pageReady)
        }
        inNotebook {
            open("p2")
            changePages { remove("p2") }
            until("on to the page after it") { view.currentPageId == "p3" }
            settle("on p3")
            assertTrue("which takes the pen", view.pageReady)
            model.changePage(PageRequest.to("p2", PageMove.RETURN), inStrip = true)
            isClosed("back to it from QuickNav")
            turnTo("p3")
            deleteNotebook()
            isClosed("the notebook deleted")
        }
        inNotebook {
            withhold("p1")
            open()
            changePages { remove("p0") }
            until("on to one that is here already") { view.currentPageId == "p2" }
            check("on p2")
        }
        // The view comes to rest on the deleted page while the strip without it is read.
        inNotebook {
            open()
            val read = CompletableDeferred<Unit>()
            data.beforeStripRead = { read.await() }
            changePages { remove("p1") }
            delay(500.milliseconds)
            drag(y = -A4_SHEET.height)
            until("on the deleted page") { view.currentPageId == "p1" }
            read.complete(Unit)
            until("off it") { !view.shows("p1") }
            check("the toolbar follows")
        }
    }

    /** Ink moved on from page to page, one of which is deleted then: undo doesn't bring it back where it began as well. */
    @Test(timeout = 60_000)
    fun inkMovedOverADeletedPage_isThereOnce() = inNotebook(List(6) { SLIDE_SHEET }, settings = { it.copy(writeBesideSheet = true) }) {
        store(stroke("p0", 200 to 100, 400 to 160, id = "a"))
        open()
        for (page in 1..3) {
            assertEquals("selected", 1, select(on("p${page - 1}", 150, 50, 450, 200)).size)
            putDown(y = SLIDE_SHEET.height)
            turnTo("p$page")
        }
        suspend fun saved() = savedIdsByPage().mapValues { it.value.size }
        assertEquals("moved on", mapOf("p3" to 1), saved())
        changePages { remove("p2") }
        until("p2 leaves the strip") { !view.shows("p2") }
        settle("without p2")
        repeat(3) { undo() }
        assertEquals("there once", mapOf("p3" to 1), saved())
    }

    private suspend fun TestNotebook.storeInkOn(vararg on: String) {
        for (page in on) store(stroke(page, 100 to 100, 700 to 1500, id = "on $page"))
    }
}
