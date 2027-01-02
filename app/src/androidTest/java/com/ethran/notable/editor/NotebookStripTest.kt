package com.ethran.notable.editor

import androidx.compose.ui.geometry.Offset
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.testing.A4_SHEET
import com.ethran.notable.testing.SLIDE_SHEET
import com.ethran.notable.testing.TestNotebook
import com.ethran.notable.testing.VIEW_HEIGHT
import com.ethran.notable.testing.VIEW_WIDTH
import com.ethran.notable.testing.inNotebook
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val MIXED = listOf(A4_SHEET, SheetSize(700, 990), A4_SHEET, SheetSize(1240, 700), A4_SHEET, A4_SHEET)

/**
 * A notebook's pages below each other as one strip: scrolled, zoomed and turned, while the pages come into memory and
 * leave it again. The screen has to show what a new drawing of it shows.
 */
@RunWith(AndroidJUnit4::class)
class NotebookStripTest {

    @Test(timeout = 120_000)
    fun scrolling_atSeveralZooms() {
        for ([zoom, besideToo] in listOf(1f to false, 1f to true, 1.37f to false, 0.43f to false)) {
            for (hasInk in listOf(false, true)) inNotebook(MIXED, settings = { it.copy(writeBesideSheet = besideToo) }) {
                if (hasInk) storeStrokes()
                open()
                zoomTo(zoom)
                ready()
                val random = Random((zoom * 100).toInt())
                repeat(6) { round ->
                    repeat(8) { pan(random.nextInt(-60, 60) + random.nextFloat(), -random.nextInt(-150, 420) + random.nextFloat()) }
                    if (round % 2 == 0) rest()
                    ready()
                    checkPicture("round $round at $zoom, ink: $hasInk, beside the pages too: $besideToo", isExact = !hasInk)
                }
                // One may be drawn while it is still being recorded. More would be recordings that don't last.
                val again = editor.penRuns.values.sumOf { it - 1 }
                assertTrue("the slow pen drew $again of ${editor.penRuns.size} strokes again", again <= editor.penRuns.size / 10)
            }
        }
    }

    @Test(timeout = 120_000)
    fun zooming_again_and_again() = inNotebook(MIXED) {
        storeStrokes()
        open("p1")
        val random = Random(3)
        repeat(8) { round ->
            repeat(5) {
                val by = ScreenTransform(
                    pan = Offset(random.nextInt(-9, 9) + .4f, random.nextInt(-30, 10) + .3f), scaleFactor = .9f + random.nextFloat() * .22f,
                    zoomPivotPx = Offset(random.nextInt(VIEW_WIDTH).toFloat(), random.nextInt(VIEW_HEIGHT).toFloat()),
                )
                view.previewTransform(view.currentPageId, listOf(by))
            }
            if (round % 3 == 0) delay(300.milliseconds) // The fingers rest: the strip is drawn meanwhile.
            view.settleTransform(view.currentPageId, emptyList(), snapPivotPx = Offset(400f, 500f).takeIf { round % 2 == 0 })
            view.focusCentrePage()
            ready()
            checkPicture("zoom $round")
            repeat(5) { pan(3.3f, -37.7f) }
            checkPicture("scrolled after zoom $round")
        }
    }

    @Test(timeout = 60_000)
    fun pages_comeIntoView_beforeTheZoomEnds() = inNotebook(List(8) { A4_SHEET }) {
        storeStrokes()
        open()
        zoomTo(1f)
        assertFalse("out of view", "p1" in pagesOnScreen())
        // Scrolled by parts of a pixel, as fingers do.
        for (scale in listOf(.7f, .7f))
            view.previewTransform(view.currentPageId, listOf(ScreenTransform(pan = Offset(0f, -30.3f), scaleFactor = scale)))
        until("p1 shows its strokes") { "p1" in pagesOnScreen() && inkShownOn("p1") > 0 }
        // While the fingers rest, the strip isn't drawn again and again.
        withTimeout(5.seconds) { while (withTimeoutOrNull(300.milliseconds) { CanvasEventBus.refreshUiImmediately.drop(1).first() } != null) yield() }
        rest()
        check("zoomed out")
    }

    @Test(timeout = 120_000)
    fun asFarAsItGoes_upAndDown() = inNotebook(List(3) { SLIDE_SHEET }) {
        storeStrokes()
        open()
        val random = Random(5)
        repeat(10) { round ->
            zoomTo(.6f + random.nextFloat())
            val way = if (random.nextBoolean()) -1 else 1
            repeat(40) { pan(0f, way * 97.3f) }
            rest()
            checkPicture("at the end, round $round")
        }
    }

    /** The page at the middle has the focus: the toolbar and the page commands go by it. */
    @Test(timeout = 60_000)
    fun theFocus_movesAtRest_andMovesNothingElse() = inNotebook(MIXED) {
        storeStrokes()
        open()
        pan(0f, -1000f)
        ready()
        assertEquals("while it moves", "p0", view.currentPageId)
        val before = picture()
        val at = view.scroll
        val showing = view.currentShowing
        view.focusCentrePage()
        assertEquals("at rest", "p1", view.currentPageId)
        // It is 700 wide on a strip of 1240, and the first one 1000.
        assertEquals("the same place, seen from there", Offset(at.x - 150, at.y - 1400), view.scroll)
        assertTrue("no pixel has changed", before.contentEquals(picture()))
        assertEquals("a stroke begun before still counts", showing, view.currentShowing)
        check("the toolbar follows")
    }

    @Test(timeout = 60_000)
    fun pages_loadAroundTheView_andAreLetGo() = inNotebook(List(40) { A4_SHEET }) {
        storeStrokes()
        val read = CompletableDeferred<Unit>()
        val loads = ConcurrentHashMap<String, Int>()
        data.beforePageRead = {
            loads.merge(it, 1, Int::plus)
            if (it == "p2") read.await()
        }
        open()
        pan(0f, -2000f)
        rest()
        delay(250.milliseconds)
        assertFalse("no pen while a page on the screen loads", view.pageReady)
        assertTrue("but it can be scrolled on", view.isTransformationAllowed)
        read.complete(Unit)
        ready()
        checkPicture("it was loaded late")

        loads.clear()
        repeat(60) {
            pan(0f, -700f)
            delay(4.milliseconds)
        }
        settle("a flick")
        rest()
        settle("at rest")
        delay(250.milliseconds)
        assertTrue("most of the 30 pages passed aren't loaded: $loads", loads.size <= 15)
        assertTrue("what shows is held, and not much more: ${held()}", held().containsAll(pagesOnScreen()) && held().size <= 10)
        checkPicture("after a flick")
    }

    @Test(timeout = 60_000)
    fun turningPages() = inNotebook(MIXED) {
        storeStrokes()
        open("p2")
        assertEquals("opens at the page's top", "p2" to Offset.Zero, view.currentPageId to view.scroll)
        scroll(-300)
        for (page in listOf("p3", "p5")) {
            turnTo(page)
            assertEquals("at its top", page to 0f, view.currentPageId to view.scroll.y)
            checkPicture("turned to $page")
        }
        model.changePage("p1")
        model.changePage("p4")
        check("two turns at once")
        assertEquals("only the last one counts", "p4", view.currentPageId)
        model.goToPreviousPage()
        until("the page before") { view.currentPageId == "p3" }
        check("the page before")
        model.goToNextPage()
        until("the next page") { view.currentPageId == "p4" }
        check("the next page")
    }

    /** All is asked for before anything is done. */
    @Test(timeout = 60_000)
    fun flicks_andTurns_quicklyAfterEachOther() = inNotebook {
        storeStrokes()
        open()
        val from = topOfView()
        repeat(3) { drag(y = -900) }
        check("three flicks")
        assertEquals("none is dropped", from + 2700, topOfView(), 1f)
        // A turn while a finger scrolls.
        val token = drag(y = -100, ended = false)
        model.goToNextPage()
        delay(150.milliseconds)
        repeat(5) { tower.requestTransform(token, Offset(0f, -20f), 1f, Offset.Zero) }
        tower.settleTransform(token)
        check("turned during a scroll")
        // A tap on the scroll indicator, and a page asked for while that settles.
        for (page in 2..7) {
            tower.requestScroll(Offset(0f, if (page % 2 == 0) -1500f else 1500f))
            model.changePage("p$page")
            check("p$page asked for as a scroll settles")
            assertEquals("the page asked for", "p$page", view.currentPageId)
        }
        val random = Random(5)
        repeat(25) { step ->
            when (random.nextInt(4)) {
                0 -> model.goToNextPage()
                1 -> model.goToPreviousPage()
                2 -> model.changePage(pages.random(random))
                else -> drag(y = random.nextInt(-2500, 2500), x = random.nextInt(-90, 90), steps = 4)
            }
            delay(random.nextLong(12))
            if (step % 5 == 4) check("turns and scrolls, step $step")
        }
    }

    @Test(timeout = 60_000)
    fun left_andOpenedAgain_itIsWhereItWas() = inNotebook {
        storeStrokes()
        open()
        fun place() = view.currentPageId to view.scroll.y.toInt()
        turnTo("p3")
        scroll(-1000)
        assertEquals("the focus has moved on", "p4", view.currentPageId)
        val left = place()
        reopen()
        assertEquals("come back", left, place())
        checkPicture("come back")
        scroll(-1440)
        assertEquals("the toolbar follows", "p5", model.toolbarState.value.pageId)
        model.goToNextPage()
        until("next to the page seen") { view.currentPageId == "p6" }
        settle("the next page")

        // Zoomed far out the same corner would be pages away from what was seen.
        zoomTo(.25f)
        settle("zoomed out")
        val page = view.currentPageId
        reopen()
        assertEquals("on the page left", page, view.currentPageId)
        assertTrue("which is on the screen: ${describeView()}", view.scroll.y < A4_SHEET.height && -view.scroll.y * view.zoom < VIEW_HEIGHT)
        checkPicture("left zoomed out")
    }

    /** It is drawn before anyone can post it, and not blank until later. */
    @Test(timeout = 60_000)
    fun theDeviceTurned() {
        for (isStrip in listOf(true, false)) inNotebook(List(5) { SLIDE_SHEET }, settings = { it.copy(verticalNotebooks = isStrip) }) {
            storePictures()
            open("p2")
            editor.resize(VIEW_HEIGHT, VIEW_WIDTH)
            val blank = picture().count { it == android.graphics.Color.WHITE }
            assertTrue("drawn at once, strip: $isStrip, $blank white", blank < picture().size / 2)
            settle("turned")
            checkPicture("turned, strip: $isStrip")
            editor.resize(VIEW_WIDTH, VIEW_HEIGHT)
            settle("turned back")
            checkPicture("turned back, strip: $isStrip")
        }
    }

    /** A page comes with its picture at the end of its load, and isn't drawn a second time for that. */
    @Test(timeout = 60_000)
    fun pictures_comeWithTheirPages() = inNotebook(List(24) { SLIDE_SHEET }) {
        storePictures()
        open()
        delay(300.milliseconds)
        coroutineScope {
            val late = AtomicInteger()
            val counting = launch(start = CoroutineStart.UNDISPATCHED) { CanvasEventBus.forceUpdate.collect { late.incrementAndGet() } }
            repeat(16) {
                pan(0f, -420f)
                delay(30.milliseconds)
            }
            rest()
            delay(1.seconds)
            check("after a flick")
            // From nearer a picture has no more to show, unlike a page of a PDF.
            zoomTo(1.9f)
            delay(500.milliseconds)
            check("zoomed in")
            assertEquals("pictures that came later", 0, late.get())
            counting.cancel()
        }
        assertEquals("the one in the middle", TestNotebook.PICTURE, view.windowedBitmap.getPixel(view.viewWidth / 2, view.viewHeight / 2))
    }

    /** More pages than one query takes. */
    @Test(timeout = 120_000)
    fun aVeryLongNotebook() = inNotebook(List(3000) { SheetSize(1404, 1985) }) {
        store(stroke("p2500", 100 to 100, 700 to 300, id = "ink"))
        open("p2500")
        repeat(40) { pan(0f, -31f) }
        rest()
        check("scrolled")
        assertEquals("p2500", view.currentPageId)
    }

    /** A post turns the pen off for a moment: a page that loads next to the screen isn't one. */
    @Test(timeout = 60_000)
    fun aPageLoadedOffTheScreen_isNotPosted_unlessItsInkIsOnIt() {
        for (reachesIn in listOf(false, true)) inNotebook(settings = { it.copy(writeBesideSheet = true) }) {
            // The second page begins 300 px below the screen.
            store(stroke("p1", 100 to 100, 300 to if (reachesIn) -700 else 200, id = "ink"))
            val read = CompletableDeferred<Unit>()
            data.beforePageRead = { if (it == "p1") read.await() }
            open()
            delay(100.milliseconds)
            coroutineScope {
                val posts = AtomicInteger()
                val counting = launch(start = CoroutineStart.UNDISPATCHED) { CanvasEventBus.refreshUi.collect { posts.incrementAndGet() } }
                read.complete(Unit)
                until("p1 is loaded") { nearby.isReady("p1") }
                delay(100.milliseconds)
                assertEquals("posted, its ink reaches in: $reachesIn", reachesIn, posts.get() > 0)
                counting.cancel()
            }
            checkPicture("p1 is loaded")
            assertEquals("its ink shows", reachesIn, dark(700..1099) > 200)
        }
    }

    @Test(timeout = 60_000)
    fun notebooksThatDontScroll_showOnePage() {
        suspend fun TestNotebook.showsOnePage(what: String) {
            storeStrokes()
            open(awaitsPages = false)
            until("$what is loaded") { view.pageReady }
            assertFalse("a strip with $what", view.showsStrip)
            pan(0f, -300f)
            editor.checkPicture(ignoredLinePx = 1) { "scrolled, $what" }
        }
        inNotebook(listOf(A4_SHEET, null, A4_SHEET)) { showsOnePage("an infinite page") }
        inNotebook(listOf(A4_SHEET)) {
            change("p0") { it.copy(notebookId = null) }
            showsOnePage("a page in no notebook")
        }
        inNotebook(listOf(A4_SHEET, A4_SHEET)) {
            change("p1") { it.copy(backgroundType = "coverImage", background = "iris") }
            showsOnePage("a cover")
        }
        inNotebook {
            GlobalAppSettings.updateInMemory { it.copy(verticalNotebooks = false) }
            showsOnePage("the setting off")
        }
    }

    /** It can't be a strip, so its pages aren't looked through at every turn. */
    @Test(timeout = 60_000)
    fun aNotebookWithoutPaper_readsOnlyThePageTurnedTo() = inNotebook(List(6) { null }) {
        val reads = AtomicInteger()
        data.beforeStripRead = { reads.incrementAndGet() }
        open()
        for (page in listOf("p1", "p2", "p3")) turnTo(page)
        assertEquals("times all its pages were read", 0, reads.get())
    }
}
