package com.ethran.notable.editor

import android.graphics.Color
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.R
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.PageEdit
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.LassoMode
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.handleScribbleToErase
import com.ethran.notable.editor.utils.handleSelect
import com.ethran.notable.testing.A6_SHEET
import com.ethran.notable.testing.Place
import com.ethran.notable.testing.TestNotebook
import com.ethran.notable.testing.assertSameContent
import com.ethran.notable.testing.inNotebook
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

private val NARROW = SheetSize(A6_SHEET.width / 2, A6_SHEET.height)

/** Every tool works over the breaks between the pages of a strip, and each stroke is on the page it begins on. */
@RunWith(AndroidJUnit4::class)
class StripEditingTest {

    /** Opens the strip on its second page, which is [second], with the break to the third at the middle of the view, and no ink. */
    private fun atABreak(second: SheetSize = A6_SHEET, test: suspend TestNotebook.() -> Unit) = inNotebook(
        listOf(A6_SHEET, second, A6_SHEET, A6_SHEET, A6_SHEET, A6_SHEET), settings = { it.copy(fitPortrait = FitMode.FIT_TO_WIDTH, scribbleToEraseEnabled = true) }, isStrip = true,
    ) {
        allLoaded()
        for (page in pages) data.pageDataManager.requestPageLoadJoin(page)
        view.applyEdit(PageEdit(removed = pages.map { content(it) }.reduce { a, b -> a + b })) // not a step to undo
        val _ = view.redrawIfLoaded()
        turnTo(pages[1])
        val down = at(2, 0, 0).second - view.viewHeight / 2
        view.previewTransform(view.currentPageId, listOf(ScreenTransform(pan = Offset(0f, -down.toFloat()))))
        allLoaded()
        test()
    }

    private fun TestNotebook.content(page: String) =
        PageContent(data.pageDataManager.getStrokes(page), data.pageDataManager.getImages(page))

    /** Where ([x], [y]) of page [index] is on the screen. */
    private fun TestNotebook.at(index: Int, x: Int, y: Int): Place {
        val [scroll, zoom] = checkNotNull(view.shownPages[pages[index]]).viewport
        return ((x - scroll.x) * zoom).roundToInt() to ((y - scroll.y) * zoom).roundToInt()
    }

    private fun TestNotebook.area(index: Int, left: Int, top: Int, right: Int, bottom: Int) =
        at(index, left, top).let { [x, y] -> at(index, right, bottom).let { Rect(x, y, it.first, it.second) } }

    private fun TestNotebook.strokes(index: Int): List<Stroke> = data.pageDataManager.getStrokes(pages[index])
    private fun TestNotebook.counts() = (0..3).map { strokes(it).size }

    private fun TestNotebook.assertStart(index: Int, x: Int, y: Int) {
        val start = strokes(index).single().points.first()
        assertEquals("across", x.toFloat(), start.x, 2f)
        assertEquals("down", y.toFloat(), start.y, 2f)
    }

    private val height = A6_SHEET.height

    @Test(timeout = 60_000)
    fun aStrokeOverABreak_isOnThePageItBeginsOn_andEveryEraserFindsIt() = atABreak {
        write(at(1, 100, height - 60), at(2, 160, 60))
        assertEquals(listOf(0, 1, 0, 0), counts())
        assertStart(1, 100, height - 60)
        checkPicture("written over the break")
        val written = allContent()

        erase(at(2, 100, 30), at(2, 200, 30))
        assertEquals("erased where it runs over", 0, counts().sum())
        checkPicture("erased")
        val _ = editor.history.undo()
        assertSameContent("back", written, allContent())

        eraseIn(area(2, 80, 10, 220, 50))
        assertEquals("by the lasso", 0, counts().sum())
        val _ = editor.history.undo()

        // Cut on the next page: the piece that begins there is that page's.
        area(2, 80, 20, 220, 40).run {
            erase(left to top, right to top, right to bottom, left to bottom, left to top, eraser = Eraser.TRIM)
        }
        assertEquals("a piece on each", listOf(0, 1, 1, 0), counts())
        checkPicture("trimmed")
        val _ = editor.history.undo()
        assertSameContent("whole again", written, allContent())
        checkPicture("whole again")

        write(at(2, 300, 60), at(1, 300, height - 60))
        assertEquals("upwards, from the page below", listOf(0, 1, 1, 0), counts())
    }

    @Test(timeout = 60_000)
    fun aScribbleOnANarrowPage_erasesThere() = atABreak(NARROW) {
        write(at(1, 60, height - 60), at(1, 100, height - 60))
        write(at(2, 20, 200), at(2, 60, 200))
        val zigzag = (0..8).map { at(1, if (it % 2 == 0) 50 else 110, height - 90 + it * 7) }
        val [scroll, zoom] = view.viewport.value
        val points = strokesIn(zigzag).single().map { it.copy(x = it.x / zoom + scroll.x, y = it.y / zoom + scroll.y) }
        assertNotNull("erased", handleScribbleToErase(view, points, editor.history, Pen.BALLPEN, 5f, Color.BLACK, 0L, 5000L))
        assertEquals("only the one under it", listOf(0, 0, 1, 0), counts())
        checkPicture("scribbled over")
    }

    @Test(timeout = 60_000)
    fun aSelectionOfTwoPages_movesAsOne() = atABreak(NARROW) {
        write(at(1, 60, height - 80), at(1, 100, height - 60))
        write(at(2, 160, 60), at(2, 200, 80))
        val before = allContent()
        fun around() = area(2, 80, -120, 260, 120)

        assertTrue(select(around()))
        assertEquals("of both pages", 2, selection.selection!!.content.strokes.size)
        for ([x, y] in listOf(at(1, 80, height - 70), at(2, 180, 70)))
            assertFalse("it floats, and isn't on its page", isInkAt(x.toFloat(), y.toFloat()))
        checkPicture("lifted off")
        tower.dropSelection()
        assertSameContent("put back", before, allContent())

        select(around())
        moveSelection(0, 120)
        tower.dropSelection()
        assertEquals("both begin on the third page", listOf(0, 0, 2, 0), counts())
        checkPicture("moved down")
        val _ = editor.history.undo()
        assertSameContent("undone", before, allContent())
        checkPicture("undone")
        val _ = editor.history.redo()
        assertEquals("one of each", listOf(0, 0, 2, 0), counts())
        val _ = editor.history.undo()

        // The focus moves to another page while it floats.
        select(around())
        view.previewTransform(view.currentPageId, listOf(ScreenTransform(pan = Offset(0f, -500f))))
        view.focusCentrePage()
        tower.selection.onAction(SelectionAction.Duplicate)
        moveSelection(0, 0)
        tower.dropSelection()
        assertEquals("a copy of each, in its place", listOf(0, 2, 2, 0), counts())
        for (index in 1..2) assertEquals(1, strokes(index).map { it.points.first().run { x.roundToInt() to y.roundToInt() } }.toSet().size)
        allLoaded()
        checkPicture("copied")
        assertTrue("the thumbnails of both are out of date", editor.pagesLeft.containsAll(pages.slice(1..2)))
    }

    @Test(timeout = 60_000)
    fun aLasso_selectsOnBothPages_andAPhotoGoesWithItsTop() = atABreak {
        editor.insertPhoto(editor.newPhoto(width = 60, height = 40))
        // The selection lies in the coordinates of the second page.
        selection.update { it.copy(displacement = IntOffset(0, height + 20 - it.bounds.top)) }
        tower.dropSelection()
        fun photos() = pages.take(4).map { data.pageDataManager.getImages(it).size }
        assertEquals("below the break", listOf(0, 0, 1, 0), photos())
        write(at(1, 60, height - 60), at(1, 100, height - 40))
        val around = area(1, 20, height - 100, 400, height + 200)
            .run { listOf(left to top, right to top, right to bottom, left to bottom, left to top) }
        handleSelect(view, tower.selection, LassoMode.TOUCH, editor.track(*around.toTypedArray()))
        assertEquals("the photo and the stroke", 2, selection.selection!!.content.ids.size)
        selection.update { it.copy(displacement = IntOffset(0, -130)) }
        tower.dropSelection()
        assertEquals("above it", listOf(0, 1, 0, 0), photos())
        checkPicture("moved up", ignoredLinePx = 1)
        val _ = editor.history.undo()
        assertEquals(listOf(0, 0, 1, 0), photos())
        checkPicture("undone", ignoredLinePx = 1)
    }

    @Test(timeout = 60_000)
    fun undo_goesBackThroughAllPages_andToWhereTheyChanged() = atABreak {
        val contents = mutableListOf(allContent())
        write(at(1, 100, height - 80), at(1, 200, height - 60))
        contents += allContent()
        write(at(2, 100, 60), at(2, 200, 80))
        contents += allContent()
        select(area(2, 80, 40, 220, 100))
        moveSelection(0, -130)
        tower.dropSelection()
        contents += allContent()
        assertEquals("moved over the break", listOf(0, 2, 0, 0), counts())

        turnTo(pages[3])
        allLoaded()
        for (left in listOf(2, 1, 0)) {
            val area = checkNotNull(editor.history.undo())
            assertSameContent("$left left", contents[left], allContent())
            assertTrue("it shows: ${describeView()}", area.intersect(0, 0, view.viewWidth, view.viewHeight))
            allLoaded()
            checkPicture("$left left", ignoredLinePx = 1)
        }
        assertNull("no more", editor.history.undo())
        turnTo(pages[0])
        for (there in 1..3) {
            allLoaded()
            assertNotNull(editor.history.redo())
            assertSameContent("$there there", contents[there], allContent())
        }
        allLoaded()
        checkPicture("all there", ignoredLinePx = 1)
        assertNull("no more", editor.history.redo())
    }

    /** Ink moved from a page that was deleted since has no place to go back to. */
    @Test(timeout = 60_000)
    fun undo_passesOverADeletedPage() = atABreak {
        write(at(1, 100, height - 80), at(1, 200, height - 60))
        write(at(2, 300, 100), at(2, 400, 100))
        select(area(1, 80, height - 100, 220, height - 40))
        moveSelection(0, 130)
        tower.dropSelection()
        assertEquals(listOf(0, 0, 2, 0), counts())
        data.appRepository.deletePage(pages[1])
        until("it is gone") { !view.shows(pages[1]) }
        assertNotNull("the stroke drawn on the other page", editor.history.undo())
        assertEquals("the moved one stays", 1, strokes(2).size)
        assertNull("no more", editor.history.undo())
    }

    /** What is put down where pages still load isn't lost, and a change of the notebook leaves a selection open. */
    @Test(timeout = 60_000)
    fun aSelection_outlastsLoading_andAChangeOfTheNotebook() = atABreak {
        write(at(1, 100, height - 80), at(1, 200, height - 60))
        select(area(1, 80, height - 100, 220, height - 40))
        moveSelection(0, height)
        val read = CompletableDeferred<Unit>()
        data.pageDataManager.removePage(pages[4])
        data.beforePageRead = { if (it == pages[4]) read.await() }
        view.previewTransform(view.currentPageId, listOf(ScreenTransform(pan = Offset(0f, -400f))))
        assertEquals("the pen waits", R.string.page_still_loading, view.readOnlyReason)
        data.appRepository.deletePage(pages[0])
        until("the notebook has changed") { !view.shows(pages[0]) }
        assertNotNull("still open", selection.selection)
        tower.dropSelection()
        assertEquals("put down", listOf(0, 1), (1..2).map { strokes(it).size })
        assertNull("not while it loads", editor.history.undo())
        read.complete(Unit)
        until("the pen may write") { !view.isReadOnly }
        allLoaded()
        checkPicture("put down")
        assertNotNull(editor.history.undo())
        assertEquals("back", listOf(1, 0), (1..2).map { strokes(it).size })
    }

    @Test(timeout = 60_000)
    fun belowTheLastPage_nothingCanBeWritten() = atABreak {
        turnTo(pages.last())
        view.previewTransform(view.currentPageId, listOf(ScreenTransform(pan = Offset(0f, -2000f))))
        allLoaded()
        val end = at(pages.lastIndex, 0, height).second
        assertTrue("there is room for the button: $end", end < view.viewHeight)
        for (isBeside in listOf(true, false)) {
            GlobalAppSettings.updateInMemory { it.copy(writeBesideSheet = isBeside) }
            assertEquals("beside the sheet: $isBeside", end.toFloat(), view.penArea.bottom.toFloat(), 1f)
        }
    }

    /** A cut is of one page: what is selected on another closes it, and no scroll moves ink by its line. */
    @Test(timeout = 60_000)
    fun anOpenCut_isOfThePageUnderIt() = atABreak {
        write(at(1, 100, height - 40), at(1, 200, height - 40))
        write(at(2, 100, 100), at(2, 200, 100))
        model.onToolbarAction(ToolbarAction.ChangeMode(Mode.Select))
        val y = at(2, 0, 40).second
        handleSelect(view, tower.selection, LassoMode.TOUCH, editor.track(*Array(21) { it * view.viewWidth / 20 to y }))
        assertNotNull("open", selection.firstPageCut)
        assertEquals(pages[2], selection.cutPageId)
        drag(y = 50, steps = 1)
        until("the cut is done") { selection.firstPageCut == null }
        assertNull(selection.cutPageId)
        assertEquals("the page above is left alone", (height - 40).toFloat(), strokes(1).single().points.first().y, 2f)
        assertTrue("its own ink has moved", strokes(2).single().points.first().y > 120f)
    }
}
