package com.ethran.notable.editor

import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.core.graphics.get
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.PageEdit
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.LassoMode
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.createStroke
import com.ethran.notable.editor.utils.handleDraw
import com.ethran.notable.editor.utils.handleErase
import com.ethran.notable.editor.utils.handleScribbleToErase
import com.ethran.notable.editor.utils.handleSelect
import com.ethran.notable.testing.A6_SHEET
import com.ethran.notable.testing.StrokeRow
import com.ethran.notable.testing.TestEditor
import com.ethran.notable.testing.moveViewBy
import com.ethran.notable.testing.onMain
import com.ethran.notable.testing.pinchAndSettle
import com.ethran.notable.testing.rows
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.milliseconds

/**
 * Whole sessions of editing on real pages. After every step the page must have the right strokes and photos, and the
 * screen must show what a new drawing of it shows. Every fifth step is saved, and the page read from the database must
 * be the same. In a whole session a slow pen runs at most once for each stroke.
 */
@RunWith(AndroidJUnit4::class)
class EditorSessionTest {

    @Test(timeout = 60_000)
    fun drawing_erasing_trimming() = session { drawEraseAndTrim() }

    @Test(timeout = 60_000)
    fun drawing_erasing_trimming_withARecordedPen() = session(pen = Pen.FOUNTAIN) { drawEraseAndTrim() }

    @Test(timeout = 60_000)
    fun selecting_moving_pasting() = session { selectMoveAndPaste() }

    @Test(timeout = 60_000)
    fun selecting_moving_pasting_withARecordedPen() = session(pen = Pen.FOUNTAIN) { selectMoveAndPaste() }

    @Test(timeout = 60_000)
    fun scrolling_zooming_turningPages() = session { scrollZoomAndTurnPages() }

    @Test(timeout = 60_000)
    fun scrolling_zooming_turningPages_onPaper() = session(sheet = A6_SHEET) { scrollZoomAndTurnPages() }

    @Test(timeout = 60_000)
    fun photos() = session(pen = Pen.FOUNTAIN, ignoredLinePx = 2) { addAndEditPhotos() }

    /** Undo would otherwise write to a page whose content isn't there yet. What wasn't saved is there once it is loaded. */
    @Test(timeout = 60_000)
    fun aPageStillLoading_isNotChanged() = session {
        write(50 to 100, 350 to 100)
        val first = editor.view.currentPageId
        turnTo(editor.newPage())
        val read = CompletableDeferred<Unit>()
        editor.data.beforePageRead = { read.await() }
        editor.data.pageDataManager.removePage(first)
        editor.viewModel.changePage(first)
        editor.await("the page is shown, without its content") { editor.view.currentPageId == first && !editor.view.isPageDataLoaded }
        assertNull("undone", editor.history.undo())
        assertNull("redone", editor.history.redo())
        val stroke = PageContent(listOf(createStroke(first, listOf(StrokePoint(9f, 9f), StrokePoint(90f, 90f)), 5f, Color.BLACK, Pen.BALLPEN)))
        editor.history.commit(PageEdit(added = stroke))
        ClipboardStore.set(stroke)
        editor.selection.paste()
        editor.tower.clearPage()
        CanvasEventBus.addImageByUri.value = editor.newPhoto(60, 40)
        editor.await("the photo is read") { editor.photoReads.get() > 0 }
        delay(100.milliseconds)
        assertNull("selected", editor.selection.state.selection)
        read.complete(Unit)
        editor.awaitPage(first)
        editor.await("the photo is selected once the page is loaded") { editor.selection.state.selection != null }
        check("the page is loaded")
        val _ = putDownNew(by = IntOffset(0, 50))
        undo()
        undo()
        redo()
    }

    @Test(timeout = 60_000)
    fun scrolling_zooming_turningPages_withARecordedPen() = session(pen = Pen.FOUNTAIN) { scrollZoomAndTurnPages() }

    @Ignore("#470")
    @Test(timeout = 60_000)
    fun strokesStayInOrder_drawing() = session(inOrder = true) { drawEraseAndTrim() }

    @Ignore("#470")
    @Test(timeout = 60_000)
    fun strokesStayInOrder_selecting() = session(inOrder = true) { selectMoveAndPaste() }

    private suspend fun EditorSession.drawEraseAndTrim() {
        val red = write(50 to 100, 350 to 100)
        val blue = write(200 to 50, 200 to 300)
        val word = writeWord(listOf(60 to 400, 90 to 450), listOf(90 to 400, 60 to 450))
        erase(red) { handleErase(editor.view, editor.history, editor.track(80 to 60, 80 to 140), Eraser.PEN) }
        undo()
        erase(*word) { handleErase(editor.view, editor.history, editor.track(40 to 380, 110 to 380, 110 to 470, 40 to 470), Eraser.SELECT) }
        undo()
        val middle = editor.track(150 to 80, 250 to 80, 250 to 120, 150 to 120)
        val pieces = trim(red, blue) { handleErase(editor.view, editor.history, middle, Eraser.TRIM) }
        assertEquals("two pieces of each", 4, pieces.size)
        // Their bounds are 5 wider on each side than their points.
        val inside = pieces.filter { it.left + 5 < 249 && it.right - 5 > 151 && it.top + 5 < 119 && it.bottom - 5 > 81 }
        assertEquals("left inside the lasso", emptyList<StrokeRow>(), inside)
        undo()
        redo()
        scribbleOver(*word, at = 55 to 395)
        undo()
        undo()
        redo()
        redo()
        erase(*allIds()) { editor.tower.clearPage() }
        write(300 to 300, 380 to 500)
        undoAndRedoEverything()
    }

    private suspend fun EditorSession.selectMoveAndPaste() {
        val red = write(50 to 100, 350 to 100)
        val blue = write(200 to 50, 200 to 300)
        val green = write(50 to 400, 350 to 420)
        select(red) { editor.tower.selectRectangle(Rect(40, 90, 120, 110)) }
        putDown(by = IntOffset(15, 60), moved = setOf(red))
        undo()
        redo()
        select(blue) { selectWithLasso(180 to 40, 220 to 40, 220 to 120, 180 to 120) }
        editor.selection.onAction(SelectionAction.Duplicate)
        putDown(by = IntOffset(-90, 30), copies = 1)
        select(blue) { selectWithLasso(180 to 40, 220 to 40, 220 to 120, 180 to 120) }
        drag(IntOffset(40, -20))
        selectNext(green, putsDown = blue, movedBy = IntOffset(40, -20)) {
            selectWithLasso(40 to 380, 360 to 380, 360 to 440, 40 to 440)
        }
        erase(green) { editor.selection.onAction(SelectionAction.Delete) }
        undo()
        paste(red, green)
        putDown(by = IntOffset(0, 100), copies = 2)
        insertSpace(at = 350, by = 70)
        undo()
        redo()
        undoAndRedoEverything()
    }

    private suspend fun EditorSession.scrollZoomAndTurnPages() {
        val red = write(50 to 100, 350 to 500)
        view("scroll") { moveViewBy(currentShowing, Offset(0f, 230f)) }
        val blue = write(50 to 300, 350 to 200)
        view("zoom out") { pinchAndSettle(currentShowing, 0.7f, Offset(200f, 300f)) }
        write(100 to 50, 300 to 550)
        view("scroll while zoomed") { moveViewBy(currentShowing, Offset(0f, -140f)) }
        val startOfRed = editor.view.strokes.single { it.id == red }.points.take(5).map {
            val [scroll, zoom] = editor.view.viewport.value
            SimplePointF((it.x - scroll.x) * zoom, (it.y - scroll.y) * zoom)
        }
        erase(red) { handleErase(editor.view, editor.history, startOfRed, Eraser.PEN) }
        undo()
        val first = editor.view.currentPageId
        turnTo(editor.newPage())
        write(30 to 30, 370 to 570)
        undo()
        redo()
        turnTo(first)
        undo()
        view("zoom in") { pinchAndSettle(currentShowing, 1.9f, Offset(100f, 200f)) }
        write(20 to 300, 380 to 320)
        view("turn the device") { editor.resize(600, 400) }
        write(30 to 350, 570 to 320)
        view("turn it back") { editor.resize(400, 600) }
        select(blue) { editor.selection.select(PageContent(editor.view.strokes.filter { it.id == blue })) }
        view("zoom over a selection") { pinchAndSettle(currentShowing, 0.8f, Offset(100f, 200f)) }
        putDown(by = IntOffset(33, 47), moved = setOf(blue))
        view("back to the start") { resetView(currentShowing) }
        undoAndRedoEverything()
    }

    private suspend fun EditorSession.addAndEditPhotos() {
        // Crosses the photo where that is shown first and where it ends, but not in between.
        val red = write(50 to 250, 350 to 270)
        val file = editor.newPhoto(width = 160, height = 120)
        insertPhoto(file)
        val photo = putDownNew(by = IntOffset(-30, 60))
        select(photo) { selectWithLasso(80 to 290, 260 to 290, 260 to 430, 80 to 430) }
        editor.selection.onAction(SelectionAction.Resize(20))
        putDownResized(photo, by = IntOffset(40, -50), width = 192, height = 144)
        undo()
        redo()
        view("scroll") { moveViewBy(currentShowing, Offset(0f, 170f)) }
        view("zoom out") { pinchAndSettle(currentShowing, 0.7f, Offset(200f, 300f)) }
        select(photo) { editor.selection.select(PageContent(images = editor.view.images)) }
        editor.selection.onAction(SelectionAction.Duplicate)
        val copy = putDownNew(by = IntOffset(60, 150))
        erase(copy) {
            editor.selection.select(PageContent(images = editor.view.images.filter { it.id == copy }))
            editor.selection.onAction(SelectionAction.Delete)
        }
        undo()
        erase(red) { editor.tower.clearPage() }
        undo()
        val first = editor.view.currentPageId
        turnTo(editor.newPage())
        turnTo(first)
        view("back to the start") { resetView(currentShowing) }
        view("turn the device") { editor.resize(600, 400) }
        view("turn it back") { editor.resize(400, 600) }
        undoAndRedoEverything()
        assertEquals("its file was read for its size and for its picture", 2, editor.photoReads.get())
    }

    private fun session(
        inOrder: Boolean = false, pen: Pen = Pen.BALLPEN, sheet: SheetSize? = null, ignoredLinePx: Int = if (sheet == null) 0 else 1,
        steps: suspend EditorSession.() -> Unit,
    ) =
        runBlocking {
            TestEditor().use { editor ->
                editor.open(editor.newPage(sheet))
                onMain { EditorSession(editor, inOrder, pen, ignoredLinePx).run { steps(); checkPenRuns() } }
            }
        }
}

/** What a page should have after each of its undo steps. */
private class PageStates {
    private val states = mutableListOf(emptyList<StrokeRow>())
    private var now = 0
    val strokes: List<StrokeRow> get() = states[now]
    val canUndo: Boolean get() = now > 0
    val canRedo: Boolean get() = now < states.lastIndex

    fun add(strokes: List<StrokeRow>) {
        states.subList(now + 1, states.size).clear()
        states += strokes
        now++
    }

    fun undo() = now--
    fun redo() = now++
}

/**
 * Steps of editing in [editor], each with its checks. [inOrder] checks the order of the strokes too, and [ignoredLinePx] is for
 * [TestEditor.checkPicture].
 */
private class EditorSession(
    val editor: TestEditor, private val inOrder: Boolean, private val pen: Pen, private val ignoredLinePx: Int,
) {
    private val view get() = editor.view
    private val history get() = editor.history
    private val selected get() = editor.selection.state.selection

    private val pages = mutableMapOf(view.currentPageId to PageStates())
    private val page get() = pages.getValue(view.currentPageId)

    // Short names of the strokes, in the order they came, for the messages.
    private val names = HashMap<String, String>()
    private val log = mutableListOf<String>()

    /* ---------------- steps that change the content ---------------- */

    /** Draws a stroke through [at], and returns its id. */
    suspend fun write(vararg at: Pair<Int, Int>): String = writeWord(at.asList()).single()

    /** Draws [strokes] quickly one after the other, so that they are undone at once. Returns their ids. */
    suspend fun writeWord(vararg strokes: List<Pair<Int, Int>>): Array<String> {
        editor.nowMs += 1000
        for ([i, at] in strokes.withIndex()) {
            val color = COLORS[(log.size + i) % COLORS.size]
            val points = editor.points(*at.toTypedArray())
            assertNotNull("drawn", handleDraw(view, view.currentPageId, history, 5f, color, pen, points))
            editor.nowMs += 50
        }
        var ids = emptyList<String>()
        step("write") { before, new ->
            assertEquals("new strokes", strokes.size, new.size)
            ids = new.map { it.id }
            before + new
        }
        return ids.toTypedArray()
    }

    /** [act] should take [strokes] off the page. */
    suspend fun erase(vararg strokes: String, act: suspend () -> Unit) {
        act()
        step("erase ${namesOf(*strokes)}") { before, _ -> before.filterNot { it.id in strokes } }
    }

    fun allIds(): Array<String> = page.strokes.map { it.id }.toTypedArray()

    /** [act] should leave pieces of [strokes], which lie one above the other, in their place. Returns those. */
    suspend fun trim(vararg strokes: String, act: suspend () -> Unit): List<StrokeRow> {
        act()
        var pieces = emptyList<StrokeRow>()
        step("trim ${namesOf(*strokes)}") { before, new ->
            pieces = new
            val [below, rest] = before.indexOfFirst { it.id in strokes }.let { before.take(it) to before.drop(it) }
            below + new + rest.filterNot { it.id in strokes }
        }
        return pieces
    }

    /** Scribbles over [strokes], about 45 x 60 large, from their top left corner [at]. */
    suspend fun scribbleOver(vararg strokes: String, at: Pair<Int, Int>) {
        val scribble = List(80) { i ->
            val across = i % 10 * 5
            val [x, y] = (if (i / 10 % 2 == 0) across else 45 - across) to i * 3 / 4
            editor.path(at.first + x to at.second + y).single().let { StrokePoint(it.x, it.y, pressure = 0.5f) }
        }
        val before = page.strokes
        val erased = handleScribbleToErase(
            view, scribble, history, pen, strokeSize = 5f, color = Color.BLACK, currentLastStrokeEndTime = 0, firstPointTime = 1000,
        )
        assertNotNull("taken for a scribble", erased)
        // Two undo steps: as if the scribble had been drawn, and then erased with what is under it.
        history.undo()
        step("scribble, and undo its erasing") { _, new -> before + new.single() }
        history.redo()
        step("redo the erasing") { _, _ -> before.filterNot { it.id in strokes } }
    }

    /** [act] should select [stroke]. */
    suspend fun select(stroke: String, act: suspend () -> Unit) {
        act()
        assertEquals("selected", setOf(stroke), selected?.content?.ids)
        check("select ${namesOf(stroke)}")
    }

    fun selectWithLasso(vararg at: Pair<Int, Int>) =
        handleSelect(view, editor.selection, LassoMode.TOUCH, editor.track(*at))

    /** [act] should select [stroke], and so put down the selection of [putsDown], which was dragged by [movedBy]. */
    suspend fun selectNext(stroke: String, putsDown: String, movedBy: IntOffset, act: suspend () -> Unit) {
        act()
        assertEquals("selected", setOf(stroke), selected?.content?.ids)
        step("select ${namesOf(stroke)} next") { before, _ -> before.map { if (it.id == putsDown) it.movedBy(movedBy) else it } }
    }

    /** Moves the selection on by [by], in page pixels. */
    suspend fun drag(by: IntOffset) {
        editor.selection.state.update { it.copy(displacement = it.displacement + by) }
        check("drag")
    }

    /** Drags the selection by [by] and puts it down: [moved] strokes in their place, [copies] on top. */
    suspend fun putDown(by: IntOffset, moved: Set<String> = emptySet(), copies: Int = 0) {
        drag(by)
        assertTrue("there was a selection", editor.tower.dropSelection())
        step("put down") { before, new ->
            assertEquals("copies", copies, new.size)
            before.map { if (it.id in moved) it.movedBy(by) else it } + new
        }
    }

    /** Pastes copies of [strokes] of this page. */
    suspend fun paste(vararg strokes: String) {
        ClipboardStore.set(PageContent(view.strokes.filter { it.id in strokes }))
        editor.selection.paste()
        assertEquals("pasted", strokes.size, selected?.content?.strokes?.size)
        check("paste")
    }

    /** Moves everything below the line [at] down [by]: with the select tool, a line across the page and a drag. */
    suspend fun insertSpace(at: Int, by: Int) {
        editor.viewModel.onToolbarAction(ToolbarAction.ChangeMode(Mode.Select))
        selectWithLasso(10 to at, view.viewWidth - 10 to at)
        assertNotNull("a cut is open", editor.selection.state.firstPageCut)
        val token = editor.tower.beginTransform()
        editor.tower.requestTransform(token, Offset(0f, by.toFloat()), 1f, Offset.Zero)
        editor.tower.settleTransform(token)
        editor.await("the cut closes") { editor.selection.state.firstPageCut == null }
        step("insert space") { before, _ -> before.map { if (it.top > at) it.movedBy(IntOffset(0, by)) else it } }
    }

    /** Adds the photo in [file] to the middle of the view, where it is selected until it is put down. */
    suspend fun insertPhoto(file: Uri) {
        editor.insertPhoto(file)
        val picture = selected!!.picture
        assertEquals("its picture", TestEditor.PHOTO_COLOR, picture[picture.width / 2, picture.height / 2])
        check("insert a photo")
    }

    /** Puts down a photo that isn't on the page yet, [by] from where it is shown. Returns its id. */
    suspend fun putDownNew(by: IntOffset): String {
        putDown(by, copies = 1)
        return page.strokes.last().id
    }

    /** Puts down the [photo] that was made larger. */
    suspend fun putDownResized(photo: String, by: IntOffset, width: Int, height: Int) {
        drag(by)
        val shownAt = selected!!.movedBounds
        assertEquals("its size", width to height, shownAt.width() to shownAt.height())
        editor.tower.dropSelection()
        step("put down ${namesOf(photo)} larger") { before, _ ->
            before.map {
                if (it.id != photo) it
                else it.copy(
                    left = shownAt.left.toFloat(), top = shownAt.top.toFloat(),
                    right = shownAt.right.toFloat(), bottom = shownAt.bottom.toFloat(),
                )
            }
        }
    }

    suspend fun undo() {
        page.undo()
        assertNotNull("undone", history.undo())
        check("undo")
    }

    suspend fun redo() {
        page.redo()
        assertNotNull("redone", history.redo())
        check("redo")
    }

    suspend fun undoAndRedoEverything() {
        while (page.canUndo) undo()
        assertNull("something left to undo", history.undo())
        while (page.canRedo) redo()
        assertNull("something left to redo", history.redo())
        checkSaved()
    }

    /* ---------------- steps that only change the view ---------------- */

    suspend fun view(name: String, act: suspend PageView.() -> Unit) {
        view.act()
        check(name)
    }

    suspend fun turnTo(pageId: String) {
        pages.getOrPut(pageId) { PageStates() }
        editor.turnTo(pageId)
        check("turn the page")
    }

    /* ---------------- checks ---------------- */

    /** An edit was made. [after] gives what the page should have now, from what it had and the strokes that are new. */
    private suspend fun step(name: String, after: (before: List<StrokeRow>, new: List<StrokeRow>) -> List<StrokeRow>) {
        val before = page.strokes
        val new = PageContent(view.strokes, view.images).rows().filter { stroke -> before.none { it.id == stroke.id } }
        for (stroke in new) names.getOrPut(stroke.id) { "s${names.size + 1}" }
        page.add(after(before, new))
        check(if (new.isEmpty()) name else "$name: ${namesOf(*new.map { it.id }.toTypedArray())}")
    }

    suspend fun check(name: String) {
        log += name
        for (pageId in pages.keys) {
            if (editor.data.pageDataManager.validatePageDataLoaded(pageId))
                checkContent(pageId, "in memory", editor.data.pageDataManager.run { PageContent(getStrokes(pageId), getImages(pageId)) })
        }
        editor.checkPicture(ignoredLinePx) { log.toString() }
        if (log.size % 5 == 0) checkSaved()
    }

    private suspend fun checkSaved() {
        for (pageId in pages.keys) checkContent(pageId, "from the database", editor.savedContent(pageId))
    }

    /** What was recorded has to do for every later drawing: moved, erased and undone, scrolled, and on another page. */
    fun checkPenRuns() {
        val repeated = editor.penRuns.filterValues { it > 1 }.map { [id, runs] -> "${namesOf(id)} $runs times" }
        assertEquals("the slow pen ran again, $log", emptyList<String>(), repeated)
    }

    private fun checkContent(pageId: String, where: String, content: PageContent) {
        fun List<StrokeRow>.describe() = map { "${namesOf(it.id)} ${it.left}..${it.right} x ${it.top}..${it.bottom}, ${it.pointCount} points" }
            .let { if (inOrder) it else it.sorted() }.joinToString("\n")
        val number = pages.keys.indexOf(pageId) + 1
        assertEquals("page $number $where, after $log\n", pages.getValue(pageId).strokes.describe(), content.rows().describe())
    }

    private fun namesOf(vararg ids: String) = ids.joinToString(" ") { names[it] ?: it }

    private fun StrokeRow.movedBy(by: IntOffset) =
        copy(top = top + by.y, bottom = bottom + by.y, left = left + by.x, right = right + by.x)

    private companion object {
        val COLORS = listOf(Color.RED, Color.BLUE, Color.rgb(0, 120, 0), Color.BLACK)
    }
}
