package com.ethran.notable.editor

import android.app.Application
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.testing.SheetPageViews
import com.ethran.notable.testing.createEditorViewModelForTest
import com.ethran.notable.testing.moveViewBy
import com.ethran.notable.testing.onMain
import com.ethran.notable.testing.testStroke
import com.ethran.notable.testing.waitForCondition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Space inserted with the select tool: a line from edge to edge, then a finger's drag down. */
@RunWith(AndroidJUnit4::class)
class PageCutTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val views = SheetPageViews(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        scope.cancel()
        views.close()
    }

    @Test(timeout = 30_000)
    fun dragOnAScrolledPage_movesTheInkBelowTheCutByItsWholeLength() = runBlocking {
        val pageId = views.seedPage(sheet = null)
        val above = testStroke(pageId, y = 900f)
        val below = testStroke(pageId, y = 1000f)
        views.data.db.strokeDao().create(listOf(above, below))
        val view = views.open(pageId, width = 400, height = 600)
        val viewModel = createEditorViewModelForTest(app, views.data.db)
        val history = History(view, views.data.appEventBus)
        val editor = EditorControlTower(scope, view, history, viewModel, ClipboardStore)
        onMain {
            editor.registerObservers()
            view.moveViewBy(pageId, Offset(0f, 700f))
            viewModel.onToolbarAction(ToolbarAction.ChangeMode(Mode.Select))
            viewModel.selectionState.firstPageCut =
                listOf(SimplePointF(0f, 950f), SimplePointF(400f, 950f))
        }

        // A finger's drag arrives in steps.
        var drag = 0
        onMain { drag = editor.beginTransform() }
        repeat(4) { onMain { editor.requestTransform(drag, Offset(0f, 25f), 1f, Offset.Zero) } }
        onMain { editor.settleTransform(drag) }

        assertTrue(waitForCondition(5_000) { viewModel.selectionState.firstPageCut == null })
        assertEquals("the page stays", Offset(0f, 700f), view.scroll)
        val tops = views.data.pageDataManager.getStrokes(pageId).associate { it.id to it.top }
        assertEquals(mapOf(above.id to above.top, below.id to below.top + 100f), tops)
        // The middle of the stroke, on the screen.
        val x = 120
        val y = 1004 - 700
        assertEquals("its old place", Color.WHITE, view.windowedBitmap.getPixel(x, y))
        assertNotEquals("its new place", Color.WHITE, view.windowedBitmap.getPixel(x, y + 100))
    }
}
