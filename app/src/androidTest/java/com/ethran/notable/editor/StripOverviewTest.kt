package com.ethran.notable.editor

import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.blue
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.utils.cleanAllStrokes
import com.ethran.notable.testing.A4_SHEET
import com.ethran.notable.testing.SLIDE_SHEET
import com.ethran.notable.testing.TestNotebook
import com.ethran.notable.testing.VIEW_HEIGHT
import com.ethran.notable.testing.VIEW_WIDTH
import com.ethran.notable.testing.inNotebook
import com.ethran.notable.testing.loadSlowly
import com.ethran.notable.testing.pixels
import java.util.Date
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

// Shows some nine slides.
private const val FAR_OUT = .12f

/**
 * Pages of a strip that aren't loaded show as their previews (thumbnails): until they are, and all the time in an
 * overview, a view zoomed out over more pages than are kept in memory. Nothing can be written there.
 */
@RunWith(AndroidJUnit4::class)
class StripOverviewTest {

    @Test(timeout = 60_000)
    fun pagesStillLoading_showTheirPreviews() {
        for (hasPreviews in listOf(true, false)) inNotebook(List(5) { A4_SHEET }) {
            storeStrokes()
            change("p0") { it.copy(positionY = 700) } // its end shows, and the start of p1
            if (hasPreviews) editor.renderPreviews(pages)
            // Changed since, elsewhere: its preview shows an older page.
            change("p1") { it.copy(updatedAt = Date(it.updatedAt.time + 5000)) }
            val read = CompletableDeferred<Unit>()
            data.beforePageRead = { read.await() }
            open(awaitsPages = false)
            until("the strip opens") { view.showsStrip }
            delay(400.milliseconds)
            assertEquals("still loading", false to listOf("p0", "p1"), view.pageReady to pagesOnScreen())
            assertEquals("a preview shows, if there is one", hasPreviews, inkShownOn("p0") > 300)
            assertEquals("an old one doesn't", 0, inkShownOn("p1"))
            read.complete(Unit)
            ready()
            delay(150.milliseconds)
            assertTrue("then both pages", inkShownOn("p0") > 300 && inkShownOn("p1") > 300)
            checkPicture("loaded")
            assertEquals("no preview is kept", emptyList<String>(), previewed())
        }
    }

    /** More pages show than are held. The others show as previews, which are rendered now. */
    @Test(timeout = 120_000)
    fun farOut_everyPageShows_andFewAreInMemory() = inNotebook(List(40) { SLIDE_SHEET }) {
        storeStrokes()
        open("p9")
        suspend fun everyPageShows(what: String) {
            val shown = pagesOnScreen()
            until("$what: every page shows its ink, of $shown", ms = 20_000) { pagesOnScreen().drop(1).dropLast(1).all { inkShownOn(it) > 0 } }
            val numbers = shown.map { pages.indexOf(it) }
            val near = pages.subList((numbers.first() - 2).coerceAtLeast(0), numbers.last() + 3)
            assertTrue("$what: previews far from the screen are let go: ${previewed()}", previewed().all { it in near })
        }
        zoomTo(FAR_OUT)
        assertTrue("many pages: ${pagesOnScreen()}", pagesOnScreen().size > 11)
        everyPageShows("zoomed out")
        assertTrue("few are held: ${held()}", held().size < pagesOnScreen().size)
        assertFalse("the pen", view.pageReady)
        pan(0f, -300f)
        rest()
        delay(400.milliseconds)
        everyPageShows("scrolled")
        zoomTo(1f)
        ready()
        delay(150.milliseconds)
        checkPicture("back in")
        assertEquals("no preview is kept", emptyList<String>(), previewed())
    }

    /** At a finger's speed, over pages that left the memory and came back to it. */
    @Test(timeout = 120_000)
    fun scrolledFarOut_everyPageShowsItsPicture() = inNotebook(List(40) { SLIDE_SHEET }) {
        storePictures()
        editor.renderPreviews(pages)
        open("p9")
        suspend fun check(what: String) {
            until("$what: every page shows its picture", ms = 8000) { pagesOnScreen().drop(1).dropLast(1).all { showsPicture(it) } }
            view.redrawIfLoaded()
            assertTrue("$what: and when drawn anew", pagesOnScreen().drop(1).dropLast(1).all { showsPicture(it) })
        }
        zoomTo(.16f)
        check("zoomed out")
        repeat(12) {
            pan(0f, -112f)
            delay(60.milliseconds)
        }
        rest()
        check("12 pages on")
        repeat(25) {
            pan(0f, 22f)
            delay(16.milliseconds)
        }
        rest()
        check("scrolled back")
        // A drag with a little zoom: the page that was at the middle stays on the screen.
        for ([by, scale] in listOf(-450f to .99f, -60f to 1.01f)) {
            view.settleTransform(view.currentPageId, listOf(ScreenTransform(pan = Offset(0f, by), scaleFactor = scale)), snapPivotPx = null)
            view.focusCentrePage()
        }
        check("dragged and zoomed")
    }

    /** From what zoom on is up to the app, but it goes by that alone, wherever the view is scrolled to. */
    @Test(timeout = 60_000)
    fun thePenIsOff_onlyInAnOverview() = inNotebook(List(40) { SLIDE_SHEET }) {
        open("p15")
        for (zoom in listOf(.8f, .6f, .45f, .35f, .25f, .15f)) {
            zoomTo(zoom)
            val isOverview = view.isOverview
            if (zoom == .8f) assertFalse("a page can be edited", isOverview)
            if (zoom == .15f) assertTrue("many pages can't", isOverview)
            repeat(4) { step ->
                delay(100.milliseconds)
                ready()
                assertEquals("an overview at $zoom, step $step", isOverview, view.isOverview)
                assertEquals("the pen at $zoom, step $step", !isOverview, view.pageReady)
                pan(0f, -11f)
                rest()
            }
        }
        repeat(2) { tower.selection.paste() }
        assertEquals("says so, once", 1, editor.snacks.activeSnacks.value.size)
    }

    /** What QuickNav previews is what letting go shows, and its return button brings back what was there before. */
    @Test(timeout = 120_000)
    fun quickNav_picks_andReturns() = inNotebook {
        storeStrokes()
        editor.renderPreviews(pages)
        open("p2")
        scroll(-400)
        zoomTo(.13f)
        settle("an overview")
        val overview = view.viewport.value to view.currentPageId
        val from = view.currentPageId
        val before = picture()
        fun place() = view.viewport.value to view.currentPageId
        view.onQuickNavOpened()
        for (page in listOf("p7", from, "p11", "p0")) {
            val preview = withContext(Dispatchers.IO) { view.firstBitmap(page) }.pixels()
            assertEquals("a preview moves nothing", overview, place())
            goTo(page, PageMove.PICK)
            val different = differenceTo(preview)
            assertTrue("$page shows as in its preview: $different pixels differ", different < preview.size / 200)
            assertEquals("fitted, and in focus", page to 1f, view.currentPageId to view.zoom)
            if (page != "p11") assertEquals("$page from its top", 0f, view.scroll.y)
            check("gone to $page")
            if (page != from) goTo("p5", PageMove.PICK)
            goTo(from, PageMove.RETURN)
            assertEquals("returned from $page", overview, place())
            settle("returned from $page")
            // Pages loaded meanwhile show their ink, and not their preview, which is a little softer.
            assertTrue("it is the overview again: ${differenceTo(before)} pixels differ", differenceTo(before) < before.size / 200)
        }
        goTo("p7", PageMove.PICK)
        scroll(-300)
        goTo(from, PageMove.RETURN)
        assertEquals("returned after a scroll", overview, place())

        // Opened again where it was left: that is what it returns to then.
        goTo("p7", PageMove.PICK)
        scroll(-200)
        view.onQuickNavOpened()
        val second = place()
        goTo(view.currentPageId, PageMove.RETURN)
        assertEquals("there is nothing to return from", second, place())
        goTo("p10", PageMove.PICK)
        goTo(second.second, PageMove.RETURN)
        assertEquals("returned to the second place", second, place())
        // In a view of another size that place doesn't exist.
        editor.resize(VIEW_HEIGHT, VIEW_WIDTH)
        settle("turned")
        goTo("p1", PageMove.PICK)
        goTo(second.second, PageMove.RETURN)
        assertEquals("the page from its top", second.second to 0f, view.currentPageId to view.scroll.y)
    }

    /** Far out, and while its data can't be read. */
    @Test(timeout = 60_000)
    fun aPagePicked_showsItsPreviewUntilItIsLoaded() = inNotebook(List(40) { SLIDE_SHEET }) {
        storeStrokes()
        editor.renderPreviews(pages)
        open("p9")
        zoomTo(FAR_OUT)
        ready()
        val page = pagesOnScreen().last { it !in held() }
        val read = CompletableDeferred<Unit>()
        data.beforePageRead = { read.await() }
        val preview = withContext(Dispatchers.IO) { view.firstBitmap(page) }.pixels()
        goTo(page, PageMove.PICK)
        delay(1.seconds)
        assertTrue("${differenceTo(preview)} pixels differ", differenceTo(preview) < preview.size / 200)
        read.complete(Unit)
        ready()
        delay(150.milliseconds)
        checkPicture("loaded")
    }

    /** Most pages show as previews there: what is undone shows at once, and not once there is a new preview. */
    @Test(timeout = 120_000)
    fun editsUndoneFarOut_showAtOnce() = inNotebook(List(40) { SLIDE_SHEET }, settings = { it.copy(writeBesideSheet = true) }) {
        storeStrokes()
        open("p2")
        select(Rect(100, 100, 700, 500))
        putDown(y = 2 * SLIDE_SHEET.height)
        val moved = idsByPage()
        savedIdsByPage()
        editor.renderPreviews(pages)
        goTo("p30", PageMove.PICK)
        ready()
        zoomTo(FAR_OUT)
        delay(400.milliseconds)
        assertTrue("far from it", listOf("p2", "p4").none { it in pagesOnScreen() })
        // Saving waits, so that there can't be new previews.
        val saves = CompletableDeferred<Unit>()
        data.beforeStrokeWrite = { saves.await() }
        suspend fun bothShow(what: String) = until("$what: p2 and p4 show their ink", ms = 2500) {
            listOf("p2", "p4").all { it in pagesOnScreen() && nearby.isReady(it) && inkShownOn(it) > 60 }
        }
        try {
            tower.undo()
            bothShow("undone")
            assertTrue("undone", idsByPage()["p2"].orEmpty().size > moved["p2"].orEmpty().size)
            repeat(16) { pan(0f, -110f) }
            rest()
            delay(300.milliseconds)
            assertTrue("let go", listOf("p2", "p4").none { nearby.isHeld(it) })
            repeat(16) { pan(0f, 110f) }
            rest()
            bothShow("scrolled back")

            val page = view.currentPageId
            val content = inkShownOn(page)
            cleanAllStrokes(view, editor.history)
            assertTrue("cleared, but for ink of the pages next to it: ${inkShownOn(page)} of $content", inkShownOn(page) < content / 2)
            undo()
            assertEquals("and back", content, inkShownOn(page))
        } finally {
            saves.complete(Unit) // the database can't be closed before
        }
    }

    /** A narrow page is at the height of the screen, but beside it. */
    @Test(timeout = 60_000)
    fun aPageThatShowsNothing_isWaitedFor_andItsLoadTurnsThePenOn() = inNotebook(listOf(A4_SHEET, SheetSize(300, 1400), A4_SHEET)) {
        storeStrokes()
        val read = CompletableDeferred<Unit>()
        data.beforePageRead = { if (it == "p1") read.await() }
        open()
        zoomTo(3f)
        pan(9000f, -5200f)
        rest()
        delay(300.milliseconds)
        assertFalse("still loading, ${describeView()}", view.pageReady)
        coroutineScope {
            val posts = AtomicInteger()
            val counting = launch(start = CoroutineStart.UNDISPATCHED) { CanvasEventBus.refreshUi.collect { posts.incrementAndGet() } }
            read.complete(Unit)
            ready()
            delay(150.milliseconds)
            assertEquals("the post that turns the pen on", 1, posts.get())
            counting.cancel()
        }
    }

    /** Scrolled, zoomed and picked from in an overview: once it rests, every page shows its picture. */
    @Test(timeout = 180_000)
    fun usedAtRandom_everyPageShowsItsPicture() {
        for (seed in 0 until 3) inNotebook(List(30) { SLIDE_SHEET }) { lookAround(seed) }
    }

    private suspend fun TestNotebook.lookAround(seed: Int) {
        val random = Random(seed)
        storeStrokes()
        storePictures()
        editor.renderPreviews(pages.filter { random.nextInt(8) != 0 })
        loadSlowly(upTo = 160)
        val first = pages.random(random)
        open(first)
        zoomTo(.12f + random.nextFloat() * .5f)
        repeat(16) {
            when (random.nextInt(12)) {
                in 0..6 -> {
                    val step = random.nextInt(4, 60) * if (random.nextBoolean()) 1f else -1f
                    repeat(random.nextInt(4, 34)) {
                        pan(0f, step)
                        delay(8.milliseconds)
                    }
                    if (random.nextBoolean()) rest()
                }
                7, 8 -> zoomTo((view.zoom * (.7f + random.nextFloat() * .8f)).coerceIn(.1f, .8f))
                9 -> {
                    val returns = random.nextInt(3) == 0
                    view.changePage(if (returns) PageRequest.to(first, PageMove.RETURN) else PageRequest.to(pages.random(random), PageMove.PICK))
                    if (random.nextBoolean()) delay(random.nextLong(200))
                    zoomTo(.12f + random.nextFloat() * .5f)
                }
                10 -> for (page in pages) if (random.nextInt(3) == 0) dropFromMemory(page)
                else -> delay(random.nextLong(400))
            }
        }
        rest()
        until("seed $seed: every page shows its picture", ms = 10_000) { pagesOnScreen().all { showsPictureBeside(it) } }
        ready()
        assertEquals("seed $seed: the pen is off in an overview alone, ${describeView()}", !view.isOverview, view.pageReady)
        view.redrawIfLoaded()
        assertTrue("seed $seed: drawn anew too", pagesOnScreen().all { showsPictureBeside(it) })
    }

    /** Whether the [page] has the colour of its picture somewhere on a line across its middle, ink aside, or that is off the screen. */
    private fun TestNotebook.showsPictureBeside(page: String): Boolean {
        val line = on(page, 50, 350, 950, 351)
        if (line.top !in 0 until view.viewHeight) return true
        val colours = (line.left..line.right step 5).filter { it in 0 until view.viewWidth }.map { view.windowedBitmap.getPixel(it, line.top).blue }
        return colours.isEmpty() || colours.max() in 100..200
    }

    /** Whether the middle of [page] has the colour of its picture, or is off the screen. */
    private fun TestNotebook.showsPicture(page: String): Boolean {
        val middle = on(page, 480, 340, 520, 360)
        if (!Rect(0, 0, VIEW_WIDTH, VIEW_HEIGHT).contains(middle.centerX(), middle.centerY())) return true
        return view.windowedBitmap.getPixel(middle.centerX(), middle.centerY()).blue in 100..200
    }
}
