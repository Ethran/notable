package com.ethran.notable.editor

import androidx.compose.ui.unit.IntSize
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.createBitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.notebook.NearbyPages
import com.ethran.notable.editor.notebook.NotebookLayout
import com.ethran.notable.editor.notebook.PageReader
import com.ethran.notable.editor.notebook.StripViewport
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.onMain
import com.ethran.notable.testing.waitForCondition
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/** What there is to draw of the pages of a strip as the view moves over it. */
@RunWith(AndroidJUnit4::class)
class NearbyPagesTest {
    private val data = PageDataTestHarness(ApplicationProvider.getApplicationContext())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val loads = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private fun loadOf(pageId: String) = loads.computeIfAbsent(pageId) { CompletableDeferred() }
    private val edited = mutableSetOf<String>()
    private val withoutPreview = setOf("14")

    // What was asked of the reader, in order.
    private val asked = ConcurrentLinkedQueue<String>()

    private val reader = object : PageReader {
        override fun isLoaded(pageId: String) = false
        override fun isEdited(pageId: String) = pageId in edited
        override suspend fun load(pageId: String) {
            asked += "load $pageId"
            loadOf(pageId).await()
        }
        override suspend fun prepareAhead(pageIds: Set<String>) = Unit
        override suspend fun readPreview(pageId: String, width: Int, wait: Boolean): Bitmap? {
            asked += if (wait) "make $pageId" else "read $pageId"
            return if (wait || pageId !in withoutPreview) createBitmap(width, 10) else null
        }
    }
    private val pages = NearbyPages(scope, PageLeases(data.pageDataManager), reader, onRead = {})

    @After
    fun tearDown() {
        scope.cancel()
        data.close()
    }

    private val layout = NotebookLayout(List(40) { "$it" to SheetSize(800, 1000) })

    /** A view as large as a page, with [page] at its top. */
    private fun view(page: Int, zoom: Float) =
        StripViewport(layout, layout.pages[page], PageViewport(Offset.Zero, zoom), IntSize(800, 1000))

    private fun seen(pageId: String) = when {
        pages.isReady(pageId) -> "data"
        pages.previewOf(pageId) != null -> if (pages.isHeld(pageId)) "preview, loading" else "preview"
        else -> "nothing"
    }

    private fun awaitSeen(pageId: String, what: String) =
        assertTrue("page $pageId never showed as $what: ${seen(pageId)}", waitForCondition(5000) { seen(pageId) == what })

    @Test(timeout = 30_000)
    fun aPageShowsAsItsPreviewUntilItIsLoaded_andInAnOverviewOnlyAnEditedOneIs() = runBlocking {
        onMain { pages.show(view(page = 5, zoom = 1f), scrolled = false) }
        awaitSeen("5", "preview, loading")
        assertFalse(pages.allReady(view(page = 5, zoom = 1f)))
        for (page in listOf("4", "5", "6")) loadOf(page).complete(Unit)
        awaitSeen("5", "data")
        assertTrue(pages.allReady(view(page = 5, zoom = 1f)))

        // Zoomed out over ten pages. The loaded one stays, and no page takes the pen.
        onMain { pages.show(view(page = 5, zoom = .1f), scrolled = true) }
        awaitSeen("9", "preview")
        awaitSeen("14", "preview")
        assertEquals("data", seen("5"))
        assertFalse(pages.allReady(view(page = 5, zoom = .1f)))
        edited += "14"
        onMain { pages.show(view(page = 5, zoom = .1f), scrolled = false) }
        assertEquals("until it is loaded", "preview, loading", seen("14"))
        loadOf("14").complete(Unit)
        awaitSeen("14", "data")

        // Back in on another page: what shows of it already stays until it is loaded.
        onMain { pages.show(view(page = 9, zoom = 1f), scrolled = true) }
        assertEquals("preview, loading", seen("9"))
        assertEquals("let go", "nothing", seen("14"))
        for (page in listOf("8", "9", "10")) loadOf(page).complete(Unit)
        awaitSeen("9", "data")
        assertTrue(pages.allReady(view(page = 9, zoom = 1f)))
    }

    @Test(timeout = 30_000)
    fun aPageScrolledToShowsItsPreviewBeforeItLoads_andOnePassedIsNotLoaded() = runBlocking {
        onMain {
            pages.show(view(page = 30, zoom = 1f), scrolled = true)
            pages.show(view(page = 5, zoom = 1f), scrolled = true)
        }
        awaitSeen("5", "preview, loading")
        assertTrue(waitForCondition(5000) { "load 5" in asked })
        val order = asked.toList()
        assertTrue("$order", order.indexOf("read 5") in 0 until order.indexOf("load 5"))
        assertFalse("$order", "load 30" in order)

        // In an overview only a page without a preview waits, to have one made.
        onMain { pages.show(view(page = 5, zoom = .1f), scrolled = true) }
        awaitSeen("11", "preview")
        awaitSeen("14", "preview")
        assertFalse("$asked", "make 11" in asked)
        assertTrue("$asked", asked.indexOf("read 14") in 0 until asked.indexOf("make 14"))
    }
}
