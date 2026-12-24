package com.ethran.notable.editor

import android.app.Application
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ApplicationProvider
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.utils.selectImagesAndStrokes
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.TestNotebookSeeder
import com.ethran.notable.testing.createEditorViewModelForTest
import com.ethran.notable.testing.waitForCondition
import com.ethran.notable.ui.SnackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** A selection moved, zoomed under and moved again is put back by one undo. */
@RunWith(AndroidJUnit4::class)
class SelectionPinchUndoTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val data = PageDataTestHarness(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @After
    fun tearDown() {
        scope.cancel()
        data.close()
    }

    @Test(timeout = 60000)
    fun moveZoomMove_isOneUndoStep() = runBlocking {
        val pageId = TestNotebookSeeder.seedNotebook(data.db, pageCount = 1, strokesPerPage = 5).pageIds.single()
        val view = PageView(
            context = app,
            coroutineScope = scope,
            pageDataManager = data.pageDataManager,
            pageLeases = PageLeases(data.pageDataManager),
            appRepository = data.appRepository,
            initialPageId = pageId,
            viewWidth = 400,
            viewHeight = 600,
            snackManager = SnackState(),
            onPageShown = {},
        )
        view.changePage(PageRequest.to(pageId))
        assertTrue(waitForCondition(5000) {
            view.currentPageId == pageId && view.isTransformationAllowed &&
                data.pageDataManager.validatePageDataLoaded(pageId)
        })
        val history = History(view, data.appEventBus)
        val viewModel = createEditorViewModelForTest(app, data.db, data.pageDataManager)
        val selection = viewModel.selectionState
        val tower = EditorControlTower(scope, view, history, viewModel, ClipboardStore)

        fun positions() = view.strokes.associate { it.id to (it.left to it.top) }
        val original = withContext(Dispatchers.Main) {
            tower.registerObservers()
            positions().also { selectImagesAndStrokes(scope, view, viewModel, emptyList(), view.strokes) }
        }

        withContext(Dispatchers.Main) {
            selection.selectionDisplaceOffset = IntOffset(50, 0)
            val token = tower.beginTransform()
            tower.requestTransform(token, Offset.Zero, 0.8f, Offset(200f, 300f))
            tower.settleTransform(token)
        }
        assertTrue("selection taken up after the zoom", waitForCondition(5000) { selection.selectedBitmap != null })

        withContext(Dispatchers.Main) {
            selection.selectionDisplaceOffset = IntOffset(0, 70)
            tower.dropSelection()
        }
        val moved = original.mapValues { (_, p) -> (p.first + 50) to (p.second + 70) }
        assertEquals("moved twice", moved, withContext(Dispatchers.Main) { positions() })

        withContext(Dispatchers.Main) { history.undo() }
        assertEquals("one undo puts it back", original, withContext(Dispatchers.Main) { positions() })

        withContext(Dispatchers.Main) { history.redo() }
        assertEquals("one redo moves it again", moved, withContext(Dispatchers.Main) { positions() })
    }
}
