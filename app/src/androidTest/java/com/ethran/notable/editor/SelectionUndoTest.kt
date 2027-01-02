package com.ethran.notable.editor

import android.content.Context
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.utils.LassoMode
import com.ethran.notable.editor.utils.handleSelect
import com.ethran.notable.testing.SheetPageViews
import com.ethran.notable.testing.TestNotebookSeeder
import com.ethran.notable.testing.createEditorViewModelForTest
import com.ethran.notable.testing.onMain
import com.ethran.notable.testing.waitForCondition
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** A selection floats over its page, and one undo puts back what was done to it. Each test starts with all strokes selected. */
@RunWith(AndroidJUnit4::class)
class SelectionUndoTest {

    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val views = SheetPageViews(app)
    private val scope = MainScope()
    private lateinit var view: PageView
    private lateinit var history: History
    private lateinit var tower: EditorControlTower
    private lateinit var viewModel: EditorViewModel
    private lateinit var selection: SelectionController
    private lateinit var original: Map<String, Look>

    private data class Look(val left: Float, val top: Float, val color: Int)

    private fun looks() = view.strokes.associate { it.id to Look(it.left, it.top, it.color) }

    @Before
    fun selectAllStrokes() = runBlocking {
        val pageId = TestNotebookSeeder.seedNotebook(views.data.db, pageCount = 1, strokesPerPage = 5).pageIds.single()
        viewModel = createEditorViewModelForTest(app, views.data.db, views.data.pageDataManager)
        view = views.open(pageId, width = 400, height = 600) { viewModel.selectionState.liftedIds }
        history = History(view, views.data.appEventBus)
        tower = EditorControlTower(scope, view, history, viewModel, ClipboardStore)
        selection = tower.selection
        original = looks()
        onMain {
            tower.registerObservers()
            selection.select(PageContent(view.strokes))
        }
    }

    @After
    fun tearDown() {
        runBlocking { onMain { selection.state.reset() } } // ends its fast refresh, also after a failed test
        scope.cancel()
        views.close()
    }

    private fun moveTo(x: Int, y: Int) = selection.state.update { it.copy(displacement = IntOffset(x, y)) }

    private fun isInkOnPage(): Boolean {
        val pixels = IntArray(view.viewWidth * view.viewHeight)
        view.windowedBitmap.getPixels(pixels, 0, view.viewWidth, 0, 0, view.viewWidth, view.viewHeight)
        return Color.BLACK in pixels
    }

    @Test(timeout = 60000)
    fun selectedInk_isOffThePageUntilPutDown() = runBlocking {
        onMain {
            assertFalse("left on the page", isInkOnPage())
            assertTrue(view.redrawIfLoaded()) // as when the app is resumed or the background has changed
            assertFalse("drawn on the page again", isInkOnPage())
            tower.dropSelection()
            assertTrue("put down", isInkOnPage())
        }
    }

    @Test(timeout = 60000)
    fun undoOfADeletedCopy_bringsItBackWhereItWasShown_thenTakesItAway() = runBlocking {
        onMain {
            selection.onAction(SelectionAction.Duplicate)
            val shown = selection.state.selection!!.displacement
            selection.onAction(SelectionAction.Delete)
            assertEquals("deleted", original, looks())
            history.undo()
            val withCopies = looks()
            val copies = original.values.map { it.copy(left = it.left + shown.x, top = it.top + shown.y) }
            assertEquals("copies", copies.toSet(), (withCopies - original.keys).values.toSet())
            history.undo()
            assertEquals("the copying undone", original, looks())
            history.redo()
            assertEquals("copied again", withCopies, looks())
            history.redo()
            assertEquals("deleted again", original, looks())
        }
    }

    @Test(timeout = 60000)
    fun moveZoomMove_isOneUndoStep() = runBlocking {
        val zoom = view.zoom
        onMain {
            moveTo(50, 0)
            val token = tower.beginTransform()
            tower.requestTransform(token, Offset.Zero, 0.8f, Offset(200f, 300f))
            tower.settleTransform(token)
        }
        assertTrue("zoomed", waitForCondition(5000) { view.zoom != zoom })

        onMain {
            moveTo(50, 70)
            tower.dropSelection()
            val moved = original.mapValues { [_, it] -> it.copy(left = it.left + 50, top = it.top + 70) }
            assertEquals("moved twice", moved, looks())
            history.undo()
            assertEquals("one undo", original, looks())
            history.redo()
            assertEquals("one redo", moved, looks())
        }
    }

    @Test(timeout = 60000)
    fun undoWithTheSelectionOpen_isNotTakenBackByClosingIt() = runBlocking {
        onMain {
            moveTo(50, 0)
            tower.undo()
        }
        assertTrue("undone", waitForCondition(5000) { looks() == original })
        onMain { tower.dropSelection() }
        assertEquals("closed", original, looks())
    }

    @Test(timeout = 60000)
    fun cutWithAnImageThatCantBeRead_keepsTheSelectionAndTheClipboard() = runBlocking {
        val image = Image(width = 50, height = 50, uri = "file:///missing.png", pageId = view.currentPageId)
        view.contentPainter.readImages(listOf(image), zoom = 1f)
        val copiedBefore = ClipboardStore.get()
        onMain {
            selection.select(PageContent(images = listOf(image)), lifted = PageContent())
            selection.onAction(SelectionAction.Cut)
            assertEquals("still selected", listOf(image), selection.state.selection?.content?.images)
            assertSame("what was copied before", copiedBefore, ClipboardStore.get())
        }
    }

    @Test(timeout = 60000)
    fun whileAnotherPageOpens_nothingIsSelected() = runBlocking {
        onMain {
            tower.dropSelection()
            viewModel.changePage("another page")
            selection.select(PageContent(view.strokes))
            assertNull("selected on the page being left", selection.state.selection)
        }
    }

    @Test(timeout = 60000)
    fun twoPageCuts_selectTheInkBetweenThem() = runBlocking {
        onMain {
            tower.dropSelection()
            for (y in listOf(0f, 600f)) {
                handleSelect(view, selection, LassoMode.TOUCH, listOf(SimplePointF(10f, y), SimplePointF(390f, y)))
            }
            assertEquals("selected", original.keys, selection.state.selection?.content?.ids)
            assertTrue("closed", tower.dropSelection())
            assertEquals("put down", original, looks())
        }
    }
}
