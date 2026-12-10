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
import com.ethran.notable.editor.utils.loadHQPagePreview
import com.ethran.notable.editor.utils.saveHQPagePreview
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.TestNotebookSeeder
import com.ethran.notable.testing.moveViewBy
import com.ethran.notable.testing.testStroke
import com.ethran.notable.testing.waitForCondition
import com.ethran.notable.ui.SnackState
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.DomainError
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
import java.util.concurrent.atomic.AtomicInteger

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
    fun pagesLeft_areHandedOver_onlyOnceTheirEditsAreSaved() = runBlocking {
        // The store's own saves are seen apart from the saver's.
        val storeSaves = CompletableDeferred<Unit>()
        val saver = spyk(data.pageSaver)
        coEvery { saver.saveAll() } coAnswers { storeSaves.complete(Unit); callOriginal() }
        val store = PagePreviewStore(app, data.pageDataManager, data.appRepository, saver)
        val (untouched, edited) = TestNotebookSeeder.seedNotebook(data.db, pageCount = 2, strokesPerPage = 5).pageIds
        // Every stroke write waits until released, whoever saves: the store, or the saver on its own.
        val release = CompletableDeferred<Unit>()
        data.beforeStrokeWrite = { release.await() }
        val stroke = testStroke(edited, y = 300f)

        showAndClose(store, untouched)
        showAndClose(store, edited) { it.addStrokes(listOf(stroke)) }

        // The store saves before it hands over: once it starts saving, nothing is handed over yet.
        withTimeout(20000) { storeSaves.await() }
        val handedOver = mutableSetOf<String>()
        while (true) handedOver += store.pagesLeft.tryReceive().getOrNull() ?: break
        assertFalse("handed over before its edit was saved", edited in handedOver)

        release.complete(Unit)
        withTimeout(20000) {
            while (edited !in handedOver) handedOver += store.pagesLeft.receive()
        }
        assertTrue("untouched page handed over", untouched in handedOver)
        assertTrue("edit saved by the hand-over", data.storedStrokes(edited).any { it.id == stroke.id })
    }

    @Test(timeout = 60000)
    fun pagesLeft_waitForTheNextSave_whenTheirSaveFails() = runBlocking {
        val storeSaves = AtomicInteger()
        val saver = spyk(data.pageSaver)
        coEvery { saver.saveAll() } coAnswers {
            if (storeSaves.incrementAndGet() == 1) AppResult.Error(DomainError.DatabaseError("test")) else callOriginal()
        }
        val store = PagePreviewStore(app, data.pageDataManager, data.appRepository, saver)
        val edited = TestNotebookSeeder.seedNotebook(data.db, pageCount = 1, strokesPerPage = 5).pageIds.single()
        val stroke = testStroke(edited, y = 300f)

        showAndClose(store, edited) { it.addStrokes(listOf(stroke)) }

        val handedOver = withTimeout(20000) { store.pagesLeft.receive() }
        assertEquals(listOf(edited), handedOver)
        // Saved by the store's next try, or by the saver on its own meanwhile.
        assertTrue("handed over only once its edit is saved", data.storedStrokes(edited).any { it.id == stroke.id })
    }

    @Test(timeout = 60000)
    fun pagesSaved_areHandedOver_whenAnotherPagesSaveFails() = runBlocking {
        val saver = spyk(data.pageSaver)
        // Every edit is written, but the save reports a failure (of some other page).
        coEvery { saver.saveAll() } coAnswers {
            callOriginal()
            AppResult.Error(DomainError.DatabaseError("test"))
        }
        val store = PagePreviewStore(app, data.pageDataManager, data.appRepository, saver)
        val edited = TestNotebookSeeder.seedNotebook(data.db, pageCount = 1, strokesPerPage = 5).pageIds.single()
        val stroke = testStroke(edited, y = 300f)

        showAndClose(store, edited) { it.addStrokes(listOf(stroke)) }

        assertEquals(listOf(edited), withTimeout(20000) { store.pagesLeft.receive() })
        assertTrue("edit saved", data.storedStrokes(edited).any { it.id == stroke.id })
    }
}
