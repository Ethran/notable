package com.ethran.notable.data

import android.app.Application
import androidx.compose.ui.geometry.Offset
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.core.graphics.createBitmap
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.utils.deletePagePreviews
import com.ethran.notable.editor.utils.loadScreenPreview
import com.ethran.notable.editor.utils.saveScreenPreview
import com.ethran.notable.io.PictureKey
import com.ethran.notable.io.pictureKeyOf
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.TestNotebookSeeder
import com.ethran.notable.testing.moveViewBy
import com.ethran.notable.testing.testStroke
import com.ethran.notable.testing.waitForCondition
import com.ethran.notable.ui.SnackState
import com.ethran.notable.utils.AppResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The previews and thumbnails of the pages an editor leaves: written even once the editor has
 * closed, fresh for as long as the page is not edited again, and removed with the page.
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
        pageIds.forEach { deletePagePreviews(app.filesDir, it) }
        data.close()
    }

    // The preview of [pageId] at the top of the page, if one of its key now is on disk.
    private fun preview(pageId: String) = runBlocking {
        val key = data.db.pageDao().getById(pageId)?.let { pictureKeyOf(it, data.appRepository.bookRepository) }
        loadScreenPreview(app.filesDir, pageId, key, PageViewport(), sheet = null, viewWidth = 0, viewHeight = 0)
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
        deletePage(data.appRepository, deletedRightAway, app.filesDir)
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

        // The store saved the edit before writing, so the preview is of the page's revision now;
        // once the page changes again, it is no longer used.
        assertEquals(AppResult.Success(Unit), data.pageSaver.saveAll())
        data.db.pageDao().touchUpdatedAt(edited, System.currentTimeMillis())
        assertEquals("preview of an older revision", null, preview(edited))

        deletePage(data.appRepository, edited, app.filesDir)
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
        val key = PictureKey(1L, null)
        saveScreenPreview(app.filesDir, createBitmap(400, 600), pageId, captured, key)

        assertNotNull(loadScreenPreview(app.filesDir, pageId, key, captured, wide, 400, 600))
        assertNull(loadScreenPreview(app.filesDir, pageId, key, PageViewport(), wide, 400, 600))
        assertNull(loadScreenPreview(app.filesDir, pageId, PictureKey(2L, null), captured, wide, 400, 600))
    }
}
