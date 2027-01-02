package com.ethran.notable.editor

import android.app.Application
import androidx.lifecycle.asFlow
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.MemorySnapshot
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.PageMemoryRow
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.TestNotebookSeeder
import com.ethran.notable.testing.createEditorViewModelForTest
import com.ethran.notable.testing.rows
import com.ethran.notable.testing.waitForCondition
import com.ethran.notable.ui.SnackState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * Turning pages in the editor: the [PageView] shows the pages asked for one at a time and leases
 * only the page it shows; the [EditorViewModel] loads around the page shown last.
 */
@RunWith(AndroidJUnit4::class)
class PageChangeTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var data: PageDataTestHarness
    private val pageDataManager get() = data.pageDataManager
    private val viewScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Before
    fun setUp() {
        data = PageDataTestHarness(app)
    }

    @After
    fun tearDown() {
        viewScope.cancel()
        data.close()
    }

    private suspend fun seedPages(count: Int): List<String> =
        TestNotebookSeeder.seedNotebook(data.db, pageCount = count, strokesPerPage = 5).pageIds

    // Shared by every view of a test, as the app shares one.
    private val pageLeases by lazy { PageLeases(pageDataManager) }

    private fun createPageView(pageId: String, onPageShown: (String) -> Unit) = PageView(
        context = app,
        coroutineScope = viewScope,
        pageDataManager = pageDataManager,
        pageLeases = pageLeases,
        appRepository = data.appRepository,
        initialPageId = pageId,
        viewWidth = 400,
        viewHeight = 600,
        snackManager = SnackState(),
        onPageShown = { shown, _ -> onPageShown(shown) },
    )

    private fun isLoaded(pageId: String) =
        pageDataManager.memorySnapshot().pages.any { it.pageId == pageId && it.loaded }

    @Test(timeout = 30000)
    fun pagesAskedForWhileAPageChangeRuns_onlyTheLastIsShown_andOnlyItIsLeased() = runBlocking {
        val [first, slow, skipped, last, after] = seedPages(5)
        val shown = ConcurrentLinkedQueue<String>()
        val slowShown = CountDownLatch(1)
        val slowMayFinish = CountDownLatch(1)
        val view = createPageView(first) { pageId ->
            shown += pageId
            if (pageId == slow) {
                slowShown.countDown()
                slowMayFinish.await(10, TimeUnit.SECONDS)
            }
        }
        assertTrue(waitForCondition(5000) { first in shown })

        view.changePage(PageRequest.to(slow))
        assertTrue(slowShown.await(5, TimeUnit.SECONDS))
        view.changePage(PageRequest.to(skipped))
        view.changePage(PageRequest.to(last))
        slowMayFinish.countDown()

        assertTrue(waitForCondition(5000) { view.currentPageId == last && isLoaded(last) })
        // Page changes run in order, so one still pending would show its page before this one.
        view.changePage(PageRequest.to(after))
        assertTrue(waitForCondition(5000) { view.currentPageId == after && isLoaded(after) })
        assertEquals(listOf(first, slow, last, after), shown.toList())
        assertEquals(listOf(after), pageDataManager.memorySnapshot().heldPageIds)
        assertEquals(data.storedStrokes(after).rows(), view.strokes.rows())
    }

    @Test(timeout = 30000)
    fun noFullRedrawBeforeThePageShownHasItsData_theLoadDoesItThen() = runBlocking {
        val [first, next] = seedPages(2)
        val readStarted = mapOf(first to CompletableDeferred<Unit>(), next to CompletableDeferred())
        val release = mapOf(first to CompletableDeferred<Unit>(), next to CompletableDeferred())
        data.beforePageRead = { pageId ->
            readStarted[pageId]?.complete(Unit)
            release[pageId]?.await()
        }
        try {
            val view = createPageView(first) {}
            withTimeout(5.seconds) { readStarted.getValue(first).await() }
            view.changePage(PageRequest.to(next))
            withTimeout(5.seconds) { readStarted.getValue(next).await() }
            // Another number each time the page on the screen is drawn on.
            suspend fun picture() = withContext(Dispatchers.Main) { view.windowedBitmap.generationId }
            assertTrue(waitForCondition(5000) { view.currentPageId == next })
            val firstPaint = picture()

            // The page left finishes loading; anything it posts to the main thread runs first.
            release.getValue(first).complete(Unit)
            pageDataManager.requestPageLoadJoin(first)
            withContext(Dispatchers.Main) {
                assertEquals(next, view.currentPageId)
                // As a background render finishing now asks: left to the load.
                assertFalse("drawn without its strokes", view.redrawIfLoaded())
            }
            assertEquals("redrawn for the page left", firstPaint, picture())

            release.getValue(next).complete(Unit)
            assertTrue("takes input once loaded", waitForCondition(5000) { view.pageReady })
            assertNotEquals("redrawn once its data is in", firstPaint, picture())
            assertTrue(view.isPageDataLoaded)
            assertEquals(data.storedStrokes(next).rows(), view.strokes.rows())
        } finally {
            release.values.forEach { it.complete(Unit) }
        }
    }

    private enum class CloseStep { ReadingFirstPage, ReadingNextPage, LeasingNextPage, LoadingNextPage }

    @Test(timeout = 60000)
    fun viewClosedAtAnyStepOfShowingAPage_leavesNothingBehind() = runBlocking {
        for (step in CloseStep.entries) {
            val [first, next] = seedPages(2)
            val view = CompletableDeferred<PageView>()
            val atClose = CompletableDeferred<MemorySnapshot>()
            suspend fun closeAt(at: CloseStep, pageId: String) {
                val pageOfStep = if (at == CloseStep.ReadingFirstPage) first else next
                if (at != step || pageId != pageOfStep || atClose.isCompleted) return
                view.await().disposeOldPage()
                atClose.complete(pageDataManager.memorySnapshot())
            }
            data.beforePageRecordRead = { pageId ->
                closeAt(CloseStep.ReadingFirstPage, pageId)
                closeAt(CloseStep.ReadingNextPage, pageId)
            }
            data.beforePageRead = { pageId -> closeAt(CloseStep.LoadingNextPage, pageId) }
            view.complete(createPageView(first) { pageId ->
                runBlocking { closeAt(CloseStep.LeasingNextPage, pageId) }
            })
            if (step != CloseStep.ReadingFirstPage) {
                assertTrue(waitForCondition(5000) { isLoaded(first) })
                view.await().changePage(PageRequest.to(next))
            }

            val closed = withTimeout(5.seconds) { atClose.await() }
            // Let the interrupted step run to its end.
            Thread.sleep(500)
            assertTrue(waitForCondition(5000) { pageDataManager.memorySnapshot().pages.none { it.loading } })

            val now = pageDataManager.memorySnapshot()
            fun MemorySnapshot.pagesWhere(has: (PageMemoryRow) -> Boolean) =
                pages.filter(has).map { it.pageId }.toSet()
            assertEquals("$step: leases", emptyList<String>(), now.heldPageIds)
            assertEquals("$step: loads", emptySet<String>(), now.pagesWhere { it.loading })
            assertTrue(
                "$step: pages loaded after the view closed",
                closed.pagesWhere { it.loaded }.containsAll(now.pagesWhere { it.loaded }),
            )
            assertTrue(
                "$step: bitmaps cached after the view closed",
                closed.pagesWhere { it.bitmapBytes > 0 }.containsAll(now.pagesWhere { it.bitmapBytes > 0 }),
            )
            data.beforePageRecordRead = {}
            data.beforePageRead = {}
        }
    }

    @Test(timeout = 30000)
    fun pageShownBeforeTheLastHasLoaded_onlyTheNewestGetsItsNeighboursPrefetched() = runBlocking {
        val pages = seedPages(5)
        val pdm = mockk<PageDataManager>(relaxed = true)
        val firstJoinStarted = CompletableDeferred<Unit>()
        coEvery { pdm.awaitPageLoad(pages[1]) } coAnswers {
            firstJoinStarted.complete(Unit)
            awaitCancellation()
        }
        val prefetched = CompletableDeferred<List<String>>()
        coEvery { pdm.prefetch(any()) } coAnswers { prefetched.complete(firstArg()) }
        val viewModel = createEditorViewModelForTest(app, data.db, pageDataManager = pdm)

        withContext(Dispatchers.Main) { viewModel.onPageShown(pages[1], notebookId = null) }
        withTimeout(5.seconds) { firstJoinStarted.await() }
        withContext(Dispatchers.Main) { viewModel.onPageShown(pages[3], notebookId = null) }

        assertEquals(listOf(pages[4], pages[2]), withTimeout(5.seconds) { prefetched.await() })
        coVerifyOrder {
            pdm.cancelLoadsExcept(setOf(pages[2], pages[0], pages[1]))
            pdm.awaitPageLoad(pages[1])
            pdm.cancelLoadsExcept(setOf(pages[4], pages[2], pages[3]))
            pdm.awaitPageLoad(pages[3])
            pdm.trimToBudget()
            pdm.prefetch(listOf(pages[4], pages[2]))
        }
        coVerify(exactly = 1) { pdm.prefetch(any()) }
    }

    /** Until the view shows a page, it isn't known whether the notebook is only read. */
    @Test(timeout = 30000)
    fun nextOnTheLastPage_makesANewOne_onlyOnceAPageIsShown() = runBlocking {
        val notebook = TestNotebookSeeder.seedNotebook(data.db, pageCount = 2, strokesPerPage = 1)
        val viewModel = createEditorViewModelForTest(app, data.db)
        suspend fun pageCountAfterNext(): Int? {
            val running = viewModel.viewModelScope.coroutineContext.job.children.toSet()
            viewModel.goToNextPage()
            (viewModel.viewModelScope.coroutineContext.job.children.toSet() - running).joinAll()
            return data.db.notebookDao().getById(notebook.notebookId)?.pageIds?.size
        }
        try {
            viewModel.loadToolbarState(notebook.notebookId, notebook.pageIds.last())
            assertEquals("while it opens", 2, pageCountAfterNext())
            withContext(Dispatchers.Main) { viewModel.onPageShown(notebook.pageIds.last(), notebook.notebookId) }
            assertEquals("once it is shown", 3, pageCountAfterNext())
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    /** Also a page in no notebook, so with no open page to save. */
    @Test(timeout = 30000)
    fun pageShown_isTheOneReopenedAtTheNextLaunch() = runBlocking {
        // Not loaded yet, so the load that the first change starts keeps the changes.
        GlobalAppSettings.resetForTest(loaded = false)
        GlobalAppSettings.updateInMemory { it.copy(reopenLastNoteOnLaunch = true) }
        val viewModel = createEditorViewModelForTest(app, data.db)
        try {
            withContext(Dispatchers.Main) { viewModel.onPageShown("quick page", notebookId = null) }
            assertEquals("quick page", GlobalAppSettings.current.lastOpenedPageId)
        } finally {
            viewModel.viewModelScope.cancel()
            GlobalAppSettings.resetForTest(loaded = false)
        }
    }

    @Test(timeout = 30000)
    fun closingEditorWithWritesPendingPersistsTheLastShownPage() = runBlocking<Unit> {
        val notebook = TestNotebookSeeder.seedNotebook(data.db, pageCount = 3, strokesPerPage = 5)
        val [first, next, last] = notebook.pageIds
        val viewModel = createEditorViewModelForTest(app, data.db)
        val view = createPageView(first) {}
        try {
            assertTrue(waitForCondition(5000) { isLoaded(first) })
            // Hold Room's writer so the editor closes before either queued write can finish.
            data.db.withTransaction {
                withContext(Dispatchers.Main) {
                    viewModel.onPageShown(next, notebook.notebookId)
                    viewModel.onPageShown(last, notebook.notebookId)
                    viewModel.onDispose(view)
                    viewModel.viewModelScope.cancel()
                }
            }
            withTimeout(5.seconds) {
                data.db.notebookDao().getByIdLive(notebook.notebookId).asFlow().first { it?.openPageId == last }
            }
        } finally {
            viewModel.viewModelScope.cancel()
            view.disposeOldPage()
        }
    }
}
