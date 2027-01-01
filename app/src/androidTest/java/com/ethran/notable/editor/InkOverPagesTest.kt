package com.ethran.notable.editor

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.handleDraw
import com.ethran.notable.editor.utils.handleErase
import com.ethran.notable.editor.utils.selectContentInRectangle
import com.ethran.notable.io.PageContentRenderer
import com.ethran.notable.io.RenderTarget
import com.ethran.notable.testing.A6_SHEET
import com.ethran.notable.testing.SheetPageViews
import com.ethran.notable.testing.createEditorViewModelForTest
import com.ethran.notable.testing.onMain
import com.ethran.notable.testing.rows
import com.ethran.notable.testing.testStroke
import com.ethran.notable.testing.waitForCondition
import com.ethran.notable.utils.AppResult
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Ink over the break between two pages of a notebook shown as a strip belongs to either, but is worked on as one. */
@RunWith(AndroidJUnit4::class)
class InkOverPagesTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val views = SheetPageViews(app)
    private val settings = GlobalAppSettings.current

    @Before
    fun setUp() = GlobalAppSettings.updateInMemory { it.copy(verticalNotebooks = true, writeBesideSheet = true) }

    @After
    fun tearDown() {
        views.close()
        GlobalAppSettings.updateInMemory { settings }
    }

    @Test(timeout = 60_000)
    fun aWordOverABreak_isSelectedMovedErasedUndoneAndSavedWhole() = runBlocking {
        val pages = views.seedNotebook(A6_SHEET, A6_SHEET)
        val view = views.open(pages[0], width = A6_SHEET.width, height = 800)
        assertTrue(waitForCondition(5000) { view.showsStrip && view.pageReady })
        val history = History(view, views.data.appEventBus)
        var time = 0L
        history.clock = { time += 1000; time }
        val viewModel = createEditorViewModelForTest(app, views.data.db, views.data.pageDataManager)
        val selection = SelectionController(MainScope(), view, history, viewModel, ClipboardStore)

        fun content() = pages.map { views.data.pageDataManager.getStrokes(it).rows() }
        fun counts() = content().map { it.size }

        // The break in the middle of the view, 400 down.
        onMain { view.settleTransform(pages[0], listOf(ScreenTransform(Offset(0f, 400f - A6_SHEET.height))), null) }
        assertTrue(waitForCondition(5000) { view.pageReady })

        // Three strokes at the break: over it for the most part above, for the most part below, and below it.
        for ((top, bottom) in listOf(340f to 440f, 380f to 520f, 450f to 500f)) onMain {
            val (scroll, zoom) = view.viewport.value
            val points = listOf(200f to top, 230f to (top + bottom) / 2, 260f to bottom)
                .map { (x, y) -> StrokePoint(x / zoom + scroll.x, y / zoom + scroll.y, pressure = .5f) }
            assertNotNull(handleDraw(view, history, 5f, Color.BLACK, Pen.BALLPEN, points))
        }
        val written = content()
        assertEquals("each on the page at its middle", listOf(1, 2), counts())

        onMain {
            selectContentInRectangle(view, selection, viewModel, Rect(150, 300, 300, 550))
            assertEquals("a rectangle selects on both", 3, selection.state.selection?.content?.strokes?.size)
            selection.state.update { it.copy(displacement = IntOffset(0, -250)) }
            selection.drop()
        }
        val moved = content()
        assertEquals("moved up, all are on the first page", listOf(3, 0), counts())

        onMain {
            val lasso = listOf(150f to 50f, 300f to 50f, 300f to 300f, 150f to 300f, 150f to 50f)
            handleErase(view, history, lasso.map { (x, y) -> SimplePointF(x, y) }, Eraser.SELECT)
        }
        assertEquals("erased there", listOf(0, 0), counts())
        onMain { history.undo() }
        assertEquals("the erase is one step", moved, content())
        onMain { history.undo() }
        assertEquals("the move is one step, back on both pages", written, content())

        assertEquals(AppResult.Success(Unit), views.data.pageSaver.saveAll())
        assertEquals("saved", written, pages.map { views.data.storedStrokes(it).rows() })
    }

    /** An export has it on both pages, but only if they scroll as one strip. */
    @Test(timeout = 60_000)
    fun inAnExportItIsOnBothPages() = runBlocking {
        val (above, below) = views.seedNotebook(SheetSize(400, 300), SheetSize(600, 300))
        // Each 8 px high, half of it over the break. The upper page lies 100 px in from the edge of the lower one.
        val strokes = listOf(testStroke(above, x = 100f, y = 296f), testStroke(below, x = 300f, y = -4f))
        views.data.db.strokeDao().create(strokes)
        val repository = views.data.appRepository
        val renderer = PageContentRenderer(app, repository.pageRepository, repository)
        suspend fun getContent(pageId: String, target: RenderTarget, rows: IntRange): List<Boolean> {
            val bitmap = renderer.renderPageBitmap(pageId, target)
            val left = if (pageId == above) 0 else 100
            return listOf(100, 200).map { x -> bitmap.hasInk(left + x..left + x + 40, rows) }
        }

        for (scrolls in listOf(true, false)) {
            GlobalAppSettings.updateInMemory { it.copy(verticalNotebooks = scrolls) }
            assertEquals("above, scrolls: $scrolls", listOf(true, scrolls), getContent(above, RenderTarget.Full, 290..299))
            assertEquals("below, scrolls: $scrolls", listOf(scrolls, true), getContent(below, RenderTarget.Full, 0..9))
            assertEquals("a thumbnail", listOf(false, true), getContent(below, RenderTarget.Thumbnail(600), 0..9))
        }
    }

    private fun Bitmap.hasInk(across: IntRange, down: IntRange) =
        across.any { x -> down.any { y -> getPixel(x, y).let { Color.alpha(it) > 128 && Color.red(it) < 128 } } }

    /** QuickNav and a sync delete pages of the notebook that is open. What is put on such a page is lost. */
    @Test(timeout = 60_000)
    fun aPageDeletedMeanwhile_leavesTheStrip() = runBlocking {
        val pages = views.seedNotebook(A6_SHEET, A6_SHEET, A6_SHEET)
        val view = views.open(pages[0], width = A6_SHEET.width, height = 800)
        assertTrue(waitForCondition(5000) { view.showsStrip && view.pageReady })
        suspend fun delete(pageId: String) = views.data.appRepository.run {
            bookRepository.removePage(checkNotNull(pageRepository.getById(pageId)?.notebookId), pageId)
            pageRepository.delete(pageId)
        }

        delete(pages[1])
        assertTrue("the strip goes on without it", waitForCondition(5000) { !view.shows(pages[1]) })
        assertEquals("the view stays where it is", pages[0], view.currentPageId)
        delete(pages[0])
        assertTrue(
            "the next page takes the place of the one in focus",
            waitForCondition(5000) { view.currentPageId == pages[2] && view.showsStrip && view.pageReady },
        )
    }
}
