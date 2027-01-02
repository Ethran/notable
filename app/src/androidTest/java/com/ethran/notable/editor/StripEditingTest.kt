package com.ethran.notable.editor

import android.graphics.Rect
import androidx.compose.ui.unit.IntRect
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.LassoMode
import com.ethran.notable.editor.utils.handleSelect
import com.ethran.notable.editor.utils.movedBy
import com.ethran.notable.testing.Place
import com.ethran.notable.testing.TestNotebook
import com.ethran.notable.testing.VIEW_HEIGHT
import com.ethran.notable.testing.VIEW_WIDTH
import com.ethran.notable.testing.inNotebook
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.hypot
import kotlin.time.Duration.Companion.milliseconds

private val WIDE = SheetSize(900, 400)

/**
 * Writing, erasing, selecting and undoing on a strip of pages: every tool works over the breaks between them, each stroke
 * is on the page it lies on, and undo goes back through all pages as one.
 */
@RunWith(AndroidJUnit4::class)
class StripEditingTest {

    @Test(timeout = 60_000)
    fun aStrokeOverABreak_isOne_forEveryTool() = inNotebook {
        store(stroke("p0", 600 to 1300, 700 to 1700, id = "old")) // written when the pen could
        open()
        scroll(-900) // the break is 500 down
        assertTrue("it shows whole", dark(400..498) > 50 && dark(502..538) > 20 && dark(542..799) > 50)
        assertEquals("one area to write in", IntRect(0, 0, VIEW_WIDTH, VIEW_HEIGHT), view.penArea)
        val blank = picture()

        assertEquals("one stroke", 1, write(200 to 440, 300 to 640))
        assertEquals("on the page at its middle", listOf(1, 1), counts("p0", "p1"))
        assertTrue("it shows on both", dark(440..496, 150..350) > 20 && dark(502..640, 150..350) > 20)
        check("written over the break")
        val both = picture()
        undo()
        checkShows("undone", blank)
        redo()
        checkShows("redone", both)

        erase(660 to 560, 700 to 800)
        assertEquals("ink of the page above is erased where it runs over this one", listOf(0, 1), counts("p0", "p1"))
        undo()
        checkShows("back", both)
        eraseIn(Rect(210, 480, 290, 600))
        assertEquals("the lasso too", listOf(1, 0), counts("p0", "p1"))
        check("erased with the lasso")
        undo()
        checkShows("back again", both)

        val old = "p0" to 1300
        assertEquals(setOf(old, "p1" to -60), starts())
        for ([by, place] in listOf(-300 to ("p0" to 1040), -20 to ("p1" to -80), 2000 to ("p2" to 540))) {
            assertEquals("selected", 1, select(Rect(150, 545, 290, 700)).size)
            putDown(y = by)
            assertEquals("moved by $by", setOf(old, place), starts())
            check("put down by $by")
            undo()
            turnTo("p0")
            scroll(-900)
            checkShows("where it was before it moved by $by", both)
        }
    }

    /** Above the first page, below the last and beside a narrower one. */
    @Test(timeout = 60_000)
    fun aroundThePages() = inNotebook(listOf(SheetSize(1000, 1400), SheetSize(600, 500))) {
        store(stroke("p1", -90 to 100, -20 to 160, id = "beside"))
        open("p1")
        assertTrue("ink beside a page shows", dark(0..1099, columns = 0..105) > 100)
        scroll(-3000)
        checkPicture("at the end")
        drag(y = 0, x = 90)
        check("moved to the side")
        assertTrue("the pen's area is in the view: ${view.penArea}", IntRect(0, 0, VIEW_WIDTH, VIEW_HEIGHT).let { it.intersect(view.penArea) == view.penArea })
    }

    @Test(timeout = 60_000)
    fun undo_goesBackThroughAllPages() = inNotebook(settings = { it.copy(writeBesideSheet = true) }) {
        open()
        scroll(-900)
        assertEquals("p1", view.currentPageId)
        val pictures = mutableListOf(picture())
        write(200 to 300, 500 to 420)
        pictures += picture()
        write(200 to 700, 500 to 800)
        pictures += picture()
        write(300 to 440, 400 to 640)
        pictures += picture()
        assertEquals("each on the page it is at", mapOf("p0" to 1, "p1" to 2), idsByPage().mapValues { it.value.size })
        assertEquals("in that page's coordinates", setOf("p0" to 1200, "p1" to 200, "p1" to -60), starts())
        checkPicture("three strokes")
        for (left in listOf(2, 1, 0)) {
            undo()
            checkShows("undone, $left left", pictures[left])
        }
        assertNull("nothing more to undo", editor.history.undo())
        for (there in 1..3) {
            redo()
            checkShows("redone, $there there", pictures[there])
        }
        undo()
        undo()
        write(600 to 200, 700 to 200)
        assertNull("a new edit ends the redo of every page", editor.history.redo())
        assertEquals("the focus stays", "p1", view.currentPageId)

        scroll(-4000)
        assertTrue("far from it", view.currentPageId in setOf("p3", "p4"))
        undo()
        settle("undone elsewhere")
        assertTrue("the view goes to the change: ${describeView()}", on("p0", 600, 1100, 700, 1101).intersects(0, 0, VIEW_WIDTH, VIEW_HEIGHT))
        assertEquals("one is left", mapOf("p0" to 1), idsByPage().mapValues { it.value.size })
        checkPicture("undone elsewhere")
    }

    @Test(timeout = 60_000)
    fun aSelection_scrollsWithItsPage_andGoesWhereItIsPutDown() = inNotebook(settings = { it.copy(writeBesideSheet = true) }) {
        store(
            stroke("p0", 200 to 1200, 300 to 1250, id = "a"), stroke("p1", 200 to 200, 400 to 260, id = "b"),
            stroke("p1", 600 to 200, 700 to 260, id = "c"),
        )
        open()
        scroll(-700) // the break is 700 down
        val before = picture()
        val around = Rect(150, 900, 450, 1050)
        fun floats() = selection.selection!!.let { checkNotNull(view.shownPages[it.pageId]).viewport.toScreen(it.movedBounds) }

        assertEquals("of the page under it", setOf("b"), select(around))
        val at = floats()
        scroll(-500)
        assertEquals("it moves with its page", Rect(at).apply { offset(0, -500) }, floats())
        assertEquals("the focus is free to move", "p1", view.currentPageId)
        scroll(500)
        assertEquals("back", at, floats())
        putDown(x = 50, y = -300)
        assertEquals("on the page above", setOf("p0" to 1200, "p0" to 1300, "p1" to 200), starts())
        checkPicture("moved over the break")
        undo()
        checkShows("the move undone", before)

        select(around)
        moveSelection(y = 80)
        undo()
        assertNull("undo puts it down first", selection.selection)
        checkShows("and takes its move back", before)

        // Its page scrolled away, and gone from memory meanwhile.
        select(around)
        scroll(-5000)
        data.pageDataManager.removePage("p1")
        putDown(y = 40)
        data.pageDataManager.requestPageLoadJoin("p1")
        assertTrue("put down all the same: ${starts()}", "p1" to 240 in starts())
        undo()
        settle("undone")
        assertFalse("its move is undone: ${starts()}", "p1" to 240 in starts())

        // Copied on one page, and pasted with another in focus.
        turnTo("p0")
        scroll(-700)
        checkShows("the same place", before)
        select(around)
        val copied = selection.selection!!.content.movedBy(-view.scroll)
        tower.dropSelection()
        ClipboardStore.set(copied)
        tower.selection.paste()
        assertEquals("pasted to the page in focus", view.currentPageId, selection.selection?.content?.strokes?.single()?.pageId)
        tower.dropSelection()
        checkPicture("pasted")
        undo()
        checkShows("the paste undone", before)

        // Duplicated with another page in focus than the one it was selected on.
        select(around)
        scroll(-700)
        assertNotEquals("another page is in focus", view.currentPageId, selection.selection?.pageId)
        tower.selection.onAction(SelectionAction.Duplicate)
        tower.dropSelection()
        assertTrue("the copy is beside it: ${starts()}", "p1" to 250 in starts())

        // Undo brings a paste back that was deleted before it was on a page, and then takes it away.
        undo()
        val start = starts()
        tower.selection.paste()
        tower.selection.onAction(SelectionAction.Delete)
        undo()
        assertEquals("it is back", start.size + 1, starts().size)
        undo()
        assertEquals("and away again", start, starts())
    }

    @Test(timeout = 60_000)
    fun aSelection_putDownPagesAway_staysThere() = inNotebook(List(6) { WIDE }, settings = { it.copy(writeBesideSheet = true) }) {
        store(stroke("p0", 200 to 100, 400 to 160, id = "a"), stroke("p5", 200 to 100, 400 to 160, id = "z"))
        open()
        val before = picture()
        val around = Rect(150, 50, 450, 200)
        val other = "p5" to 100 // if that page is in memory
        for ([by, place] in listOf(850 to ("p2" to 150), 500 to ("p1" to 200), 0 to ("p0" to 100))) {
            assertEquals("selected", 1, select(around).size)
            putDown(y = by)
            assertEquals("moved by $by", setOf(place), starts() - other)
            checkPicture("moved by $by")
            if (by != 0) undo()
            checkShows("back from $by", before)
        }
        turnTo("p5")
        assertEquals(setOf("z"), select(on("p5", 150, 50, 450, 200)))
        putDown(y = -850)
        assertEquals("two pages up", setOf("p3" to 50), starts() - ("p0" to 100))
        check("two pages up")
        undo()
        // The editor is left while it is held over the page after next.
        turnTo("p0")
        select(around)
        moveSelection(y = 850)
        reopen()
        assertEquals("put down where it was", setOf("p2" to 150), starts() - other)
        assertTrue("and it shows", dark(940..1020) > 200)
    }

    /** Its frame is over the edge of the page, but its ink isn't. */
    @Test(timeout = 60_000)
    fun aSelectionByTheEdgeOfItsPage_movesAsFarAsItIsDragged() = inNotebook {
        store(stroke("p0", 300 to 1330, 500 to 1383, id = "low"))
        open()
        scroll(-700)
        focusOn("p0")
        for ([x, y, place] in listOf(Triple(40, 0, "p0" to 1330), Triple(-30, -5, "p0" to 1325), Triple(0, 200, "p1" to 130))) {
            assertEquals("selected", 1, select(on("p0", 290, 1320, 520, 1390)).size)
            putDown(x, y)
            assertEquals("moved by $x, $y", setOf(place), starts())
            undo()
        }
    }

    @Test(timeout = 60_000)
    fun erasing_takesTheInkOfEveryPageUnderIt() = inNotebook(settings = { it.copy(writeBesideSheet = true) }) {
        store(
            stroke("p0", 300 to 1300, 400 to 1700, id = "over"), stroke("p0", 100 to 1350, 200 to 1350, id = "near"),
            stroke("p1", 200 to 200, 600 to 200, id = "own"), stroke("p1", 200 to 900, 600 to 900, id = "below"),
        )
        open("p1")
        val before = picture()
        val all = idsByPage()
        val at = view.viewport.value
        erase(360 to 180, 410 to 220)
        assertEquals("both strokes there", mapOf("p0" to setOf("near"), "p1" to setOf("below")), idsByPage())
        check("erased on two pages")
        undo()
        assertEquals("undone at once", all, idsByPage())
        assertEquals("the view stays, the change is on it", "p1" to at, view.currentPageId to view.viewport.value)
        checkShows("undone", before)
        erase(300 to 880, 320 to 920)
        assertEquals(setOf("own"), idsByPage()["p1"])
        undo()

        // Trimmed, each page's strokes are cut where the lasso is. The upper piece of "over" lies on p1 for the most part.
        eraseIn(Rect(340, 150, 440, 240), Eraser.TRIM)
        assertEquals("pieces", listOf(1, 5), counts("p0", "p1"))
        assertTrue("both are cut: ${idsByPage()}", idsByPage().values.none { "over" in it || "own" in it })
        check("trimmed on two pages")
        undo()
        assertEquals("whole again", all, idsByPage())
        checkShows("as at first", before)
    }

    /** What a selection has lifted off its pages isn't on them until it is put down, however they are drawn anew. */
    @Test(timeout = 60_000)
    fun liftedInk_isOffItsPages() {
        for (isStrip in listOf(true, false)) inNotebook(settings = { it.copy(verticalNotebooks = isStrip) }) {
            store(stroke("p0", 200 to 900, 400 to 960, id = "a"), stroke("p1", 200 to 100, 400 to 160, id = "b"))
            open()
            scroll(-700)
            val before = picture()
            val area = Rect(150, 100, 450, 1000)
            fun content() = darkIn(area)
            assertTrue("ink at first", content() > 300)
            assertEquals("of the pages shown", if (isStrip) setOf("a", "b") else setOf("a"), select(area))
            assertEquals("lifted", 0, content())
            val top = view.scroll.y
            scroll(-1500)
            scroll(1500)
            focusOn("p0")
            // A page by itself ends before it has gone so far.
            pan(0f, view.scroll.y - top)
            assertEquals("scrolled back in without it", 0, content())
            view.redrawIfLoaded()
            assertEquals("drawn anew without it", 0, content())
            editor.resize(VIEW_HEIGHT, VIEW_WIDTH)
            editor.resize(VIEW_WIDTH, VIEW_HEIGHT)
            settle("turned twice")
            assertEquals("turned and back without it", 0, content())
            tower.dropSelection()
            checkPicture("put back")
            if (isStrip) checkShows("the same screen", before) // a page by itself has moved with the turns

            select(area)
            putDown(x = 20, y = -30)
            assertTrue("it shows where it was put", content() > 300)
            assertEquals("the same stroke", setOf("a"), idsByPage()["p0"])
            checkPicture("put down")
            select(area)
            tower.selection.onAction(SelectionAction.Delete)
            assertEquals("deleted", 0, content())
            undo()
            assertTrue("and back", content() > 300)
            val strokes = idsByPage()
            select(area)
            tower.selection.onAction(SelectionAction.Duplicate)
            assertTrue("a copy lifts nothing", content() > 300 && selection.selection != null)
            undo()
            assertNull("undone, the copy is gone", selection.selection)
            assertEquals(strokes, idsByPage())
            checkPicture("the copy undone")
        }
    }

    /** A page cut is open, and something is selected on another page: the cut is over, and no scroll moves ink by its line. */
    @Test(timeout = 60_000)
    fun anOpenCut_endsWithASelectionOnAnotherPage() = inNotebook(settings = { it.copy(writeBesideSheet = true) }) {
        for (page in listOf("p0", "p1"))
            store(*Array(5) { stroke(page, 200 to 200 + it * 250, 400 to 220 + it * 250, id = "$page-$it") })
        open()
        model.onToolbarAction(ToolbarAction.ChangeMode(Mode.Select))
        scroll(-850)
        val before = starts()
        handleSelect(view, tower.selection, LassoMode.TOUCH, editor.track(*Array(20) { 5 + it * 42 to 300 }))
        assertNotNull("a cut is open", selection.firstPageCut)
        assertEquals("p0", selection.cutPageId)
        val around = listOf(150 to 750, 450 to 750, 450 to 850, 150 to 850, 150 to 750)
        handleSelect(view, tower.selection, LassoMode.TOUCH, editor.track(*around.toTypedArray()))
        assertEquals("selected on the next page", setOf("p1-0"), selection.selection?.content?.ids)
        scroll(200)
        assertEquals("the view was moved, not the ink", before, starts())
        tower.dropSelection()
        assertNull("the cut is closed", selection.firstPageCut)
        assertEquals(before, starts())
    }

    /** From one end of the notebook to the other, undone from the middle: the view goes to where the ink comes to. */
    @Test(timeout = 60_000)
    fun aMoveFarAway_undoneFromTheMiddle() = inNotebook(settings = { it.copy(writeBesideSheet = true) }) {
        store(stroke("p1", 200 to 200, 400 to 260, id = "far"))
        open("p1")
        assertEquals(setOf("far"), select(Rect(150, 150, 450, 300)))
        putDown(y = 8 * 1400)
        turnTo("p5")
        for (page in listOf("p1", "p9")) {
            if (page == "p1") undo() else redo()
            check("the move brought it to $page")
            assertEquals(setOf(page to 200), starts())
            assertTrue("the view is there: ${describeView()}", on(page, 200, 200, 400, 260).intersects(0, 0, VIEW_WIDTH, VIEW_HEIGHT))
            turnTo("p5")
        }
    }

    /** The view turns with a selection open that is in the lower part of the screen. */
    @Test(timeout = 60_000)
    fun theDeviceTurned_withASelection() = inNotebook {
        store(stroke("p1", 200 to 60, 400 to 120, id = "b"))
        open()
        scroll(-500)
        assertEquals(setOf("b"), select(Rect(150, 950, 450, 1090)))
        moveSelection(x = 30, y = 40)
        editor.resize(VIEW_HEIGHT, VIEW_WIDTH)
        settle("turned")
        assertEquals("it is still up", setOf("b"), selection.selection?.content?.ids)
        tower.dropSelection()
        check("put down after the turn")
        assertEquals("where it was moved", setOf("p1" to 100), starts())
    }

    /** The page it was made on has dropped out of memory: it is shown, and has the change once it is loaded. */
    @Test(timeout = 60_000)
    fun undo_onAPageThatHasToBeLoaded() = inNotebook {
        open()
        write(100 to 100, 300 to 300)
        val strokes = savedIdsByPage()
        turnTo("p8")
        delay(100.milliseconds)
        data.pageDataManager.removePage("p0")
        val read = CompletableDeferred<Unit>()
        data.beforePageRead = { if (it == "p0") read.await() }
        tower.undo()
        read.complete(Unit)
        settle("loaded")
        delay(100.milliseconds)
        if (data.pageDataManager.getStrokes("p0").isNotEmpty()) undo()
        check("undone once it is loaded")
        assertEquals("gone", emptyMap<String, Set<String>>(), savedIdsByPage())
        redo()
        check("redone")
        assertEquals(strokes, savedIdsByPage())
    }

    /** A lasso eraser flicked across a stroke, as by a hand: a slight curve through it, and not around it. */
    @Test(timeout = 60_000)
    fun theLassoEraser_flickedAcrossAStroke() {
        fun flick(from: Place, to: Place, bend: Float): Array<Place> = Array(40) { i ->
            val at = i / 39f
            val [x, y] = to.first - from.first to to.second - from.second
            val aside = bend * 4 * at * (1 - at) / hypot(x.toFloat(), y.toFloat())
            (from.first + x * at - y * aside).toInt() to (from.second + y * at + x * aside).toInt()
        }
        for (isStrip in listOf(true, false)) inNotebook(settings = { it.copy(verticalNotebooks = isStrip) }) {
            open()
            // A perfectly straight one encloses nothing.
            for (bend in listOf(3f, 12f)) for ([from, to] in listOf((782 to 752) to (400 to 1000), (520 to 700) to (540 to 1030))) {
                write(342 to 848, 642 to 900, 360 to 950, 651 to 1000, 350 to 1074)
                erase(*flick(from, to, bend), eraser = Eraser.SELECT)
                assertEquals("bent by $bend, $from to $to, strip: $isStrip", emptyMap<String, Set<String>>(), idsByPage())
            }
        }
    }

    @Test(timeout = 60_000)
    fun aPhoto_putDownOverABreak() = inNotebook(settings = { it.copy(writeBesideSheet = true) }) {
        store(stroke("p0", 300 to 1200, 500 to 1600, id = "under"))
        open()
        scroll(-850) // the break is 550 down, the middle of the view
        editor.insertPhoto(editor.newPhoto(width = 200, height = 160))
        putDown(y = 30)
        fun photoIsOn() = pages.filter { data.pageDataManager.getImages(it).isNotEmpty() }
        assertEquals("on the page at its middle", listOf("p1"), photoIsOn())
        editor.checkPicture(ignoredLinePx = 1) { "put down over the break" }
        assertEquals("with the stroke under it, from the page above", 2, select(Rect(290, 480, 530, 548)).size)
        putDown(y = -60)
        assertEquals("now it is that one's", listOf("p0"), photoIsOn())
        settle("moved up")
        editor.checkPicture(ignoredLinePx = 1) { "moved up over the break" }
        scroll(-1300)
        scroll(1300)
        editor.checkPicture(ignoredLinePx = 1) { "scrolled away and back" }
        undo()
        assertEquals(listOf("p1"), photoIsOn())
        undo()
        assertEquals("the photo undone", emptyList<String>(), photoIsOn())
        editor.checkPicture(ignoredLinePx = 1) { "all undone" }
    }

    private fun TestNotebook.counts(vararg pages: String) = pages.map { strokesOn(it).size }
}
