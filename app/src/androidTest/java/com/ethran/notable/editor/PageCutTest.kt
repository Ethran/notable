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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Space inserted with the select tool: a line from edge to edge, then one finger's drag down. */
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
    fun dragOnAScrolledPage_movesTheInkBelowTheCut_asOneEdit() = runBlocking {
        val pageId = views.seedPage(sheet = null)
        val above = testStroke(pageId, y = 900f)
        val below = testStroke(pageId, y = 1000f)
        views.data.db.strokeDao().create(listOf(above, below))
        val view = views.open(pageId, width = 400, height = 600)
        val viewModel = createEditorViewModelForTest(app, views.data.db)
        val history = History(view, views.data.appEventBus)
        val editor = EditorControlTower(scope, view, history, viewModel, ClipboardStore)
        fun tops() = views.data.pageDataManager.getStrokes(pageId).associate { it.id to it.top }
        val written = tops()
        onMain {
            editor.registerObservers()
            view.moveViewBy(pageId, Offset(0f, 650f))
            viewModel.onToolbarAction(ToolbarAction.ChangeMode(Mode.Select))
            viewModel.selectionState.firstPageCut =
                listOf(SimplePointF(0f, 950f), SimplePointF(400f, 950f))
        }

        // A tap on a scroll strip still scrolls, and a drag up inserts nothing.
        onMain { editor.requestScroll(Offset(0f, -50f)) }
        assertTrue("scrolled", waitForCondition(5_000) { view.scroll == Offset(0f, 700f) })
        onMain { editor.insertSpace(-100f) }
        assertEquals(written, tops())
        assertTrue("still open", editor.isPageCutOpen)

        onMain { editor.insertSpace(100f) }
        assertFalse("done", editor.isPageCutOpen)
        assertEquals("the page stays", Offset(0f, 700f), view.scroll)
        assertEquals(mapOf(above.id to above.top, below.id to below.top + 100f), tops())
        // The middle of the stroke, on the screen.
        val x = 120
        val y = 1004 - 700
        assertEquals("its old place", Color.WHITE, view.windowedBitmap.getPixel(x, y))
        assertNotEquals("its new place", Color.WHITE, view.windowedBitmap.getPixel(x, y + 100))

        onMain { history.undo() }
        assertEquals("one undo", written, tops())
    }
}
