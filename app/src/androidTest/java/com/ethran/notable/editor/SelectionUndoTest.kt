package com.ethran.notable.editor

import android.content.Context
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.state.ClipboardContent
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.utils.LassoMode
import com.ethran.notable.editor.utils.handleSelect
import com.ethran.notable.testing.SheetPageViews
import com.ethran.notable.testing.TestNotebookSeeder
import com.ethran.notable.testing.createEditorViewModelForTest
import com.ethran.notable.testing.onMain
import com.ethran.notable.testing.pinchAndSettle
import com.ethran.notable.testing.waitForCondition
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
            selection.select(emptyList(), view.strokes)
        }
    }

    @After
    fun tearDown() {
        runBlocking { onMain { selection.state.reset() } } // ends its fast refresh, also after a failed test
        ClipboardStore.set(null)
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
    fun undoOfADeletedCopy_bringsItBackWhereItWasShown() = runBlocking {
        onMain {
            selection.onAction(SelectionAction.Duplicate)
            val shown = selection.state.selection!!.displacement
            selection.onAction(SelectionAction.Delete)
            assertEquals("deleted", original, looks())
            history.undo()
            val copies = original.values.map { it.copy(left = it.left + shown.x, top = it.top + shown.y) }
            assertEquals("copies", copies.toSet(), (looks() - original.keys).values.toSet())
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
            val moved = original.mapValues { (_, it) -> it.copy(left = it.left + 50, top = it.top + 70) }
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
    fun recolourWithoutAMove_isAnUndoStep() = runBlocking {
        onMain {
            selection.onAction(SelectionAction.Recolour(Color.RED))
            tower.dropSelection()
            assertEquals("recoloured", original.mapValues { (_, it) -> it.copy(color = Color.RED) }, looks())
            history.undo()
            assertEquals("one undo", original, looks())
        }
    }

    @Test(timeout = 60000)
    fun recolourThenDelete_isUndoneToTheOriginalColours() = runBlocking {
        onMain {
            selection.onAction(SelectionAction.Recolour(Color.RED))
            selection.onAction(SelectionAction.Delete)
            assertTrue("deleted", view.strokes.isEmpty())
            history.undo()
            assertEquals("one undo", original, looks())
        }
    }

    @Test(timeout = 60000)
    fun pasteFromTheToolbar_landsInTheMiddleOfTheView_andIsAnUndoStep() = runBlocking {
        onMain {
            tower.dropSelection()
            ClipboardStore.set(ClipboardContent(strokes = view.strokes))
            view.pinchAndSettle(view.currentPageId, 0.8f)
            assertTrue("a pen tap pastes after a copy", ClipboardStore.tapPastes)
            selection.state.firstPageCut = listOf(SimplePointF(0f, 10f), SimplePointF(400f, 10f))
            selection.paste(centre = null)
            assertNull("the next drag moves the page cut", selection.state.firstPageCut)
            assertFalse("a pen tap pastes again", ClipboardStore.tapPastes)
            val pasted = view.viewport.value.toScreen(selection.state.selection!!.movedBounds)
            assertEquals("across", view.viewWidth / 2f, pasted.exactCenterX(), 2f)
            assertEquals("down", view.viewHeight / 2f, pasted.exactCenterY(), 2f)
            tower.dropSelection()
            assertEquals("pasted", 2 * original.size, view.strokes.size)
            history.undo()
            assertEquals("one undo", original, looks())
        }
    }

    @Test(timeout = 60000)
    fun pasteWhileAnotherPageOpens_isRefusedAndCanBeRepeated() = runBlocking {
        onMain {
            tower.dropSelection()
            ClipboardStore.set(ClipboardContent(strokes = view.strokes))
            viewModel.changePage("another page")
            selection.paste(centre = null)
            assertNull("pasted on the page being left", selection.state.selection)
            assertTrue("a pen tap still pastes", ClipboardStore.tapPastes)
        }
    }

    @Test(timeout = 60000)
    fun whileAnotherPageOpens_nothingIsSelected() = runBlocking {
        onMain {
            tower.dropSelection()
            viewModel.changePage("another page")
            selection.select(emptyList(), view.strokes)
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
            assertEquals("selected", original.keys, selection.state.selection?.strokes?.map { it.id }?.toSet())
            assertTrue("closed", tower.dropSelection())
            assertEquals("put down", original, looks())
        }
    }
}
