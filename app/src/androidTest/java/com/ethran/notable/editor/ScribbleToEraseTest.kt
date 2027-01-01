package com.ethran.notable.editor

import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.handleScribbleToErase
import com.ethran.notable.testing.SheetPageViews
import com.ethran.notable.testing.onMain
import com.ethran.notable.testing.testStroke
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScribbleToEraseTest {
    private val views = SheetPageViews(ApplicationProvider.getApplicationContext())
    private val settings = GlobalAppSettings.current

    @After
    fun tearDown() {
        GlobalAppSettings.updateInMemory { settings }
        views.close()
    }

    @Test(timeout = 60000)
    fun aScribble_isOnThePageOnlyOnceItIsUndone() = runBlocking {
        GlobalAppSettings.updateInMemory { it.copy(scribbleToEraseEnabled = true) }
        val pageId = views.seedPage(sheet = null)
        val written = testStroke(pageId) // 100 to 140 across, 100 to 108 down
        views.data.db.strokeDao().create(listOf(written))
        val view = views.open(pageId, width = 400, height = 600)
        val history = History(view, views.data.appEventBus)
        // Eight times across the stroke, there and back.
        val scribble = List(80) { i ->
            val across = i % 10 * 5f
            StrokePoint(x = if (i / 10 % 2 == 0) 95f + across else 145f - across, y = 98f + i / 8f, pressure = 0.5f)
        }
        onMain {
            val erased = handleScribbleToErase(
                view, scribble, history, Pen.BALLPEN, strokeSize = 5f, color = Color.BLACK,
                currentLastStrokeEndTime = 0, firstPointTime = 1000,
            )
            assertNotNull("taken for a scribble", erased)
            val unsaved = views.data.pageDataManager.takeUnsaved().getValue(pageId)
            assertEquals("what there is to save", mapOf(written.id to null), unsaved.strokes)

            history.undo()
            assertEquals("strokes after one undo", 2, view.strokes.size)
            history.undo()
            assertEquals("after two", listOf(written.id), view.strokes.map { it.id })
        }
    }
}
