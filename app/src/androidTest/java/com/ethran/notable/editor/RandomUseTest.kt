package com.ethran.notable.editor

import android.graphics.Color
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.createStroke
import com.ethran.notable.editor.utils.handleDraw
import com.ethran.notable.editor.utils.handleErase
import com.ethran.notable.testing.A6_SHEET
import com.ethran.notable.testing.StrokeRow
import com.ethran.notable.testing.TestEditor
import com.ethran.notable.testing.moveViewBy
import com.ethran.notable.testing.onMain
import com.ethran.notable.testing.pinchAndSettle
import com.ethran.notable.testing.rows
import com.ethran.notable.utils.AppResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ThreadLocalRandom
import kotlin.random.Random

/**
 * The editor used at random, without waiting for anything, while pages load slowly and drop out of memory: on pages
 * with and without paper, with a photo each, and in a view that changes its size. What lands on a page depends on the
 * timing, so only the end is checked: the screen shows the page, the database has what is in memory, and undo takes
 * every page back to where it began.
 *
 * A seed gives the same actions again, but not their timing.
 */
@RunWith(AndroidJUnit4::class)
class RandomUseTest {
    @Test(timeout = 60_000)
    fun noStrokeIsLostOrDoubled() = runBlocking {
        for (seed in 0 until 6) TestEditor().use { RandomUse(it, seed).run() }
    }
}

private const val ACTIONS = 60

// On each page, with its selections put down: fewer than can be undone.
private const val MAX_EDITS = 15

private class RandomUse(private val editor: TestEditor, private val seed: Int) {
    private val random = Random(seed)
    private val view get() = editor.view
    private val log = mutableListOf<String>()

    // Three are edited, as many as keep their undo steps. The last is only looked at.
    private lateinit var pages: List<String>
    private val edits = HashMap<String, Int>()

    // As in the editor, one change of the view at a time.
    private val viewportMutex = Mutex()

    suspend fun run() {
        val sheet = if (seed % 2 == 0) null else A6_SHEET
        pages = List(4) { editor.newPage(sheet) }
        val photo = editor.newPhoto(width = 120, height = 80)
        for (page in pages) {
            val strokes = List(4) { i ->
                val points = List(20) { StrokePoint(30f + 90 * i + 4 * it, 60f + 130 * i + it, pressure = 0.5f) }
                createStroke(page, points, strokeSize = 9f, Color.RED, Pen.FOUNTAIN)
            }
            editor.data.db.strokeDao().create(strokes)
            editor.data.db.ImageDao().create(Image(x = 140, y = 200, width = 120, height = 80, uri = photo.toString(), pageId = page))
        }
        val initial = pages.associateWith { editor.savedContent(it).rows().toSet() }
        editor.data.beforePageRead = {
            val slow = ThreadLocalRandom.current()
            delay(if (slow.nextInt(3) == 0) slow.nextLong(150) else slow.nextLong(10))
        }
        editor.open(pages[0])
        GlobalAppSettings.updateInMemory { it.copy(writeBesideSheet = seed % 4 == 1) }
        coroutineScope {
            repeat(ACTIONS) {
                val act = nextAction()
                launch(Dispatchers.Main) { act() }
                delay(random.nextLong(if (random.nextInt(6) == 0) 100 else 12))
            }
        }
        onMain {
            editor.tower.dropSelection()
            editor.awaitPage(editor.viewModel.pageRequest.value?.pageId ?: pages[0])
            editor.checkPicture(ignoredLinePx = 2) { report() }
            for (page in pages) check(page, "at the end")
            for (page in pages) {
                editor.turnTo(page)
                while (editor.history.undo()) Unit
                assertEquals("everything undone, ${report()}", initial[page], check(page, "undone").toSet())
            }
        }
    }

    /** [page] must be on the screen as it is in memory, and in the database. Returns its strokes and photos. */
    private suspend fun check(page: String, moment: String): List<StrokeRow> {
        editor.turnTo(page)
        editor.checkPicture(ignoredLinePx = 2) { "$moment, ${report()}" }
        val content = PageContent(view.strokes, view.images).rows()
        assertEquals("each stroke once, $moment, ${report()}", content.size, content.distinctBy { it.id }.size)
        assertEquals("in the database, $moment, ${report()}", content.toSet(), editor.savedContent(page).rows().toSet())
        return content
    }

    private fun report() = (listOf("seed $seed:") + log).joinToString("\n")

    /** What to do next, chosen now and done later. It does nothing if the editor wouldn't take it by then. */
    private fun nextAction(): suspend () -> Unit {
        val (x, y) = random.nextInt(20, 380) to random.nextInt(20, 580)
        val to = x + random.nextInt(-150, 150) to y + random.nextInt(-200, 200)
        val wait = random.nextLong(25)
        val page = pages.random(random)
        return when (random.nextInt(24)) {
            in 0..5 -> action("write") {
                penDown(wait) {
                    val before = view.strokes.size
                    handleDraw(view, view.currentPageId, editor.history, 9f, Color.BLUE, Pen.FOUNTAIN, editor.points(x to y, to))
                        .also { assertEquals("the stroke is on the page, ${report()}", before + 1, view.strokes.size) }
                }
            }
            6 -> action("erase") {
                penDown(wait) { handleErase(view, editor.history, editor.path(x to y, to), Eraser.PEN) }
            }
            7 -> action("trim") {
                penDown(wait) { handleErase(view, editor.history, editor.path(x to y, to, x to to.second), Eraser.TRIM) }
            }
            8, 9 -> action("undo") { editor.tower.dropSelection(); editor.history.undo() }
            10 -> action("redo") { editor.tower.dropSelection(); editor.history.redo() }
            11 -> action("select and drag") {
                if (canEdit()) {
                    editor.tower.selectRectangle(Rect(x - 90, y - 90, x + 90, y + 90))
                    if (isSelecting()) edits.merge(view.currentPageId, 1, Int::plus)
                    editor.selection.state.update { it.copy(displacement = IntOffset(to.first - x, to.second - y)) }
                }
            }
            12 -> action("duplicate") {
                if (isSelecting() && edits.getOrDefault(view.currentPageId, 0) < MAX_EDITS) {
                    edits.merge(view.currentPageId, 1, Int::plus)
                    editor.selection.onAction(SelectionAction.Duplicate)
                }
            }
            13 -> action("put down") { editor.tower.dropSelection() }
            14 -> action("scroll") { changeView { moveViewBy(currentPageId, Offset(0f, (to.second - y).toFloat())) } }
            15 -> action("zoom") {
                val factor = 0.7f + wait / 40f
                changeView { pinchAndSettle(currentPageId, factor, Offset(x.toFloat(), y.toFloat())) }
            }
            16, 17 -> action("turn to page ${pages.indexOf(page)}") { editor.viewModel.changePage(page) }
            18, 19 -> action("drop page ${pages.indexOf(page)} from memory") {
                if (editor.data.pageDataManager.validatePageDataLoaded(page)) editor.data.pageDataManager.removePage(page)
            }
            20 -> action("turn the device") {
                // A gesture belongs to one size of the view.
                viewportMutex.withLock { if (view.isLandscape) editor.resize(400, 600) else editor.resize(600, 400) }
            }
            // As the page slider does, before the page is chosen.
            21, 22 -> action("preview page ${pages.indexOf(page)}") { withContext(Dispatchers.IO) { view.firstBitmap(page) } }
            else -> action("save") { assertTrue("saved", editor.data.pageSaver.saveAll() is AppResult.Success) }
        }
    }

    private fun action(name: String, act: suspend () -> Unit): suspend () -> Unit = {
        log += "$name, on page ${pages.indexOf(view.currentPageId)}"
        act()
    }

    private fun isSelecting() = editor.selection.state.selection != null

    private fun canEdit() = view.pageReady && !isSelecting() && view.currentPageId != pages.last() &&
        edits.getOrDefault(view.currentPageId, 0) < MAX_EDITS

    /** The pen goes down now and up after [wait]: then [edit] is made, if the same page still takes it, as `OnyxInputHandler` does. */
    private suspend fun penDown(wait: Long, edit: () -> Rect?) {
        val showing = view.currentShowing
        if (!canEdit()) return
        delay(wait)
        if (showing != view.currentShowing || !canEdit()) return
        editor.nowMs += 1000
        if (edit() != null) edits.merge(view.currentPageId, 1, Int::plus)
    }

    private suspend fun changeView(step: suspend PageView.() -> Unit) =
        viewportMutex.withLock { if (view.isTransformationAllowed) view.step() }
}
