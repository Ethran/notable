package com.ethran.notable.data

import android.app.Application
import androidx.compose.ui.geometry.Offset
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.core.graphics.createBitmap
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.utils.deletePagePreviews
import com.ethran.notable.editor.utils.loadHQPagePreview
import com.ethran.notable.editor.utils.saveHQPagePreview
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.TestNotebookSeeder
import com.ethran.notable.testing.moveViewBy
import com.ethran.notable.testing.testStroke
import com.ethran.notable.testing.waitForCondition
import com.ethran.notable.ui.SnackState
import com.ethran.notable.utils.AppResult
import io.mockk.coEvery
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The previews of the pages an editor leaves: written even once the editor has closed, fresh for as
 * long as the page is not edited again, and removed with the page. The pages left are handed to the
 * thumbnail queue once their edits are saved.
 */
@RunWith(AndroidJUnit4::class)
class PagePreviewStoreTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var data: PageDataTestHarness
    private val pageIds = mutableListOf<String>()

    @Before
    fun setUp() {
        data = PageDataTestHarness(app)
    }

    @After
    fun tearDown() {
        pageIds.forEach { deletePagePreviews(app, it) }
        data.close()
    }

    // The preview of [pageId] at the top of the page, if it is on disk and not older than
    // [updatedAtMs].
    private fun preview(pageId: String, updatedAtMs: Long? = null) =
        loadHQPagePreview(app, pageId, PageViewport(), sheet = null, viewWidth = 0, viewHeight = 0, pageUpdatedAtMs = updatedAtMs)

    private suspend fun createLoadedPage(): String {
        val page = Page()
        data.db.pageDao().create(page)
        data.pageDataManager.requestPageLoadJoin(page.id)
        return page.id
    }

    // Opens an editor view on [pageId], waits until the page is loaded, lets [edit] change it, and
    // closes the view and its scope, as closing the editor does.
    private fun showAndClose(store: PagePreviewStore, pageId: String, edit: (PageView) -> Unit = {}) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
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
            onPageLeft = store::request,
        )
        assertTrue(waitForCondition(5000) {
            view.isTransformationAllowed && data.pageDataManager.validatePageDataLoaded(pageId)
        })
        edit(view)
        view.disposeOldPage()
        scope.cancel()
    }

    @Test(timeout = 60000)
    fun previewsOfPagesLeft_areWrittenAfterTheEditorCloses_stayFresh_andGoWithThePage() = runBlocking {
        val store = PagePreviewStore(app, data.pageDataManager, data.appRepository, data.pageSaver)
        val (deletedRightAway, sideways, untouched, edited) =
            TestNotebookSeeder.seedNotebook(data.db, pageCount = 4, strokesPerPage = 5).pageIds
        pageIds += listOf(deletedRightAway, sideways, untouched, edited)

        showAndClose(store, deletedRightAway)
        deletePage(data.appRepository, deletedRightAway, app)
        showAndClose(store, sideways) { view ->
            runBlocking(Dispatchers.Main) { view.moveViewBy(sideways, Offset(30f, 0f)) }
            assertNotEquals("horizontal scroll of $sideways", 0f, view.viewport.value.scroll.x)
        }
        showAndClose(store, untouched)
        showAndClose(store, edited) { it.addStrokes(listOf(testStroke(edited, y = 300f))) }

        for (pageId in listOf(untouched, edited)) {
            assertTrue("preview of $pageId", waitForCondition(10000) { preview(pageId) != null })
        }
        // Pages are written in the order they were left.
        assertEquals("preview of page deleted right away", null, preview(deletedRightAway))
        // Only an unzoomed view at the page's left edge shows what the page opens at.
        assertEquals("preview of page left scrolled sideways", null, preview(sideways))

        // Saving the edit stamps the page with the time of the edit, which the preview, captured
        // after it, is newer than.
        assertEquals(AppResult.Success(Unit), data.pageSaver.saveAll())
        val updatedAt = data.db.pageDao().getById(edited)!!.updatedAt.time
        assertNotNull("preview fresh after the save", preview(edited, updatedAt))

        deletePage(data.appRepository, edited, app)
        assertEquals("preview of deleted page", null, preview(edited))
        assertNotNull("preview of the other page", preview(untouched))
    }

    /**
     * A sheet wider than the view opens at whatever x it was left at, so a preview is shown only at
     * the scroll it was captured at, on both axes: one from elsewhere would put the writing off.
     */
    @Test(timeout = 60000)
    fun aPreview_isShownOnlyAtTheScrollItWasCapturedAt() {
        val pageId = "preview-scroll-test"
        pageIds += pageId
        val wide = SheetSize(800, 1200)
        val captured = PageViewport(Offset(300f, 0f))
        saveHQPagePreview(app, createBitmap(400, 600), pageId, captured, System.currentTimeMillis())

        assertNotNull(loadHQPagePreview(app, pageId, captured, wide, 400, 600, pageUpdatedAtMs = null))
        assertNull(loadHQPagePreview(app, pageId, PageViewport(), wide, 400, 600, pageUpdatedAtMs = null))
    }

    @Test(timeout = 60000)
    fun pageLeft_isHandedOver_onlyAfterItsEditCommits() = runBlocking {
        val saveStarted = CompletableDeferred<Unit>()
        val writeStarted = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        val saver = spyk(data.pageSaver)
        coEvery { saver.saveAll() } coAnswers {
            saveStarted.complete(Unit)
            callOriginal()
        }
        val store = PagePreviewStore(app, data.pageDataManager, data.appRepository, saver)
        val pageId = createLoadedPage()
        val stroke = testStroke(pageId)
        data.beforeStrokeWrite = {
            writeStarted.complete(Unit)
            releaseWrite.await()
        }
        data.pageDataManager.addStrokes(pageId, listOf(stroke))
        store.request(pageId)

        try {
            withTimeout(10000) {
                writeStarted.await()
                saveStarted.await()
            }
            assertFalse("handed over while its write was blocked", store.pagesLeft.tryReceive().isSuccess)
        } finally {
            releaseWrite.complete(Unit)
        }

        assertEquals(listOf(pageId), withTimeout(10000) { store.pagesLeft.receive() })
        assertEquals(listOf(stroke.id), data.storedStrokes(pageId).map { it.id })
    }

    @Test(timeout = 60000)
    fun partialSave_handsOverOnlyCommittedPages_andRetriesTheRest() = runBlocking {
        val store = PagePreviewStore(app, data.pageDataManager, data.appRepository, data.pageSaver)
        val ready = createLoadedPage()
        val waiting = createLoadedPage()
        val readyStroke = testStroke(ready)
        // The stroke references a missing page, so Room rejects the write until the edit is corrected.
        val waitingStroke = testStroke("missing-page")
        val pages = data.pageDataManager
        pages.addStrokes(ready, listOf(readyStroke))
        pages.addStrokes(waiting, listOf(waitingStroke))
        store.request(ready)
        store.request(waiting)

        assertEquals(listOf(ready), withTimeout(10000) { store.pagesLeft.receive() })
        assertEquals(listOf(readyStroke.id), data.storedStrokes(ready).map { it.id })
        assertTrue(data.storedStrokes(waiting).isEmpty())

        pages.addStrokes(waiting, listOf(waitingStroke.copy(pageId = waiting)))
        assertEquals(listOf(waiting), withTimeout(10000) { store.pagesLeft.receive() })
        assertEquals(listOf(waitingStroke.id), data.storedStrokes(waiting).map { it.id })
    }
}
