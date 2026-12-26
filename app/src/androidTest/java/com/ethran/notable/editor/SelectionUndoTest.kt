package com.ethran.notable.editor

import android.content.Context
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.state.SelectionState
import com.ethran.notable.editor.utils.selectImagesAndStrokes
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** One undo puts back what was done to a selection. Each test starts with all strokes of a page selected. */
@RunWith(AndroidJUnit4::class)
class SelectionUndoTest {

    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val views = SheetPageViews(app)
    private val scope = MainScope()
    private lateinit var view: PageView
    private lateinit var history: History
    private lateinit var tower: EditorControlTower
    private lateinit var selection: SelectionState
    private lateinit var original: Map<String, Look>

    private data class Look(val left: Float, val top: Float, val color: Int)

    private fun looks() = view.strokes.associate { it.id to Look(it.left, it.top, it.color) }

    @Before
    fun selectAllStrokes() = runBlocking {
        val pageId = TestNotebookSeeder.seedNotebook(views.data.db, pageCount = 1, strokesPerPage = 5).pageIds.single()
        view = views.open(pageId, width = 400, height = 600)
        history = History(view, views.data.appEventBus)
        val viewModel = createEditorViewModelForTest(app, views.data.db, views.data.pageDataManager)
        selection = viewModel.selectionState
        tower = EditorControlTower(scope, view, history, viewModel, ClipboardStore)
        original = looks()
        onMain {
            tower.registerObservers()
            selectImagesAndStrokes(scope, view, viewModel, emptyList(), view.strokes)
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
        views.close()
    }

    @Test(timeout = 60000)
    fun moveZoomMove_isOneUndoStep() = runBlocking {
        val zoom = view.zoom
        onMain {
            selection.selectionDisplaceOffset = IntOffset(50, 0)
            val token = tower.beginTransform()
            tower.requestTransform(token, Offset.Zero, 0.8f, Offset(200f, 300f))
            tower.settleTransform(token)
        }
        assertTrue("selected again, zoomed", waitForCondition(5000) {
            selection.selectedBitmap != null && view.zoom != zoom
        })

        onMain {
            selection.selectionDisplaceOffset = IntOffset(0, 70)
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
    fun recolourWithoutAMove_isAnUndoStep() = runBlocking {
        onMain {
            tower.recolourSelection(Color.RED)
            tower.dropSelection()
            assertEquals("recoloured", original.mapValues { (_, it) -> it.copy(color = Color.RED) }, looks())
            history.undo()
            assertEquals("one undo", original, looks())
        }
    }

    @Test(timeout = 60000)
    fun recolourThenDelete_isUndoneToTheOriginalColours() = runBlocking {
        onMain {
            tower.recolourSelection(Color.RED)
            tower.deleteSelection()
            assertTrue("deleted", view.strokes.isEmpty())
            history.undo()
            assertEquals("one undo", original, looks())
        }
    }
}
