package com.ethran.notable.io

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.PageSaver
import com.ethran.notable.data.db.Page
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.editor.PageView
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.testStroke
import com.ethran.notable.testing.waitForCondition
import com.ethran.notable.ui.SnackState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

// Longer than the queue's settle delay of 2 s.
private const val PAST_SETTLE_MS = 3000L

/** The pages an editor leaves get a full-width thumbnail, once their edits are saved. */
@RunWith(AndroidJUnit4::class)
class ThumbnailQueueTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var data: PageDataTestHarness

    @Before
    fun setUp() {
        data = PageDataTestHarness(app)
    }

    @After
    fun tearDown() {
        runBlocking { scope.coroutineContext[Job]?.cancelAndJoin() }
        data.close()
    }

    // Opens an editor view on [pageId], waits until the page is loaded, lets [edit] change it, and
    // closes the view and its scope, as closing the editor does.
    private fun showAndClose(queue: ThumbnailQueue, pageId: String, edit: (PageView) -> Unit) {
        val viewScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val view = PageView(
            context = app,
            coroutineScope = viewScope,
            pageDataManager = data.pageDataManager,
            pageLeases = PageLeases(data.pageDataManager),
            appRepository = data.appRepository,
            initialPageId = pageId,
            viewWidth = 400,
            viewHeight = 600,
            snackManager = SnackState(),
            onPageLeft = queue::pageLeft,
        )
        try {
            assertTrue(waitForCondition(5000) {
                view.isTransformationAllowed && data.pageDataManager.validatePageDataLoaded(pageId)
            })
            edit(view)
        } finally {
            view.disposeOldPage()
            viewScope.cancel()
        }
    }

    private suspend fun createLoadedPage(): String {
        val page = Page()
        data.db.pageDao().create(page)
        data.pageDataManager.requestPageLoadJoin(page.id)
        return page.id
    }

    private data class Render(val pageId: String, val fullWidth: Boolean, val storedStrokeIds: List<String>)

    private val renders = Channel<Render>(Channel.UNLIMITED)

    private fun queue(saver: PageSaver = data.pageSaver): ThumbnailQueue {
        val generator = mockk<ThumbnailGenerator>()
        coEvery { generator.ensureThumbnail(any(), any()) } coAnswers {
            val pageId = firstArg<String>()
            renders.send(Render(pageId, secondArg(), data.storedStrokes(pageId).map { it.id }))
            ThumbnailResult.CURRENT
        }
        return ThumbnailQueue(app, scope, Dispatchers.IO, generator, data.appEventBus, data.appRepository, saver)
    }

    private suspend fun nextRender(): Render = withTimeout(10000) { renders.receive() }

    @Test(timeout = 30000)
    fun closingEditorRendersFullWidthOnlyAfterTheEditCommits() = runBlocking {
        val pageId = createLoadedPage()
        val stroke = testStroke(pageId)
        val writeStarted = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        data.beforeStrokeWrite = {
            writeStarted.complete(Unit)
            releaseWrite.await()
        }

        try {
            showAndClose(queue(), pageId) { it.addStrokes(listOf(stroke)) }
            withTimeout(10000) { writeStarted.await() }
            delay(PAST_SETTLE_MS)
            assertFalse("render requested while the write was blocked", renders.tryReceive().isSuccess)
        } finally {
            releaseWrite.complete(Unit)
        }
        assertEquals(Render(pageId, true, listOf(stroke.id)), nextRender())
    }

    @Test(timeout = 30000)
    fun aSaveDuringNavigationWaitsForTheEditorToSettle() = runBlocking {
        val pageId = createLoadedPage()
        val stroke = testStroke(pageId)
        val writeStarted = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        data.beforeStrokeWrite = {
            writeStarted.complete(Unit)
            releaseWrite.await()
        }
        val queue = queue()

        try {
            data.pageDataManager.addStrokes(pageId, listOf(stroke))
            queue.pageLeft(pageId)
            withTimeout(10000) { writeStarted.await() }
            // The editor settled with the page unsaved; then another page is shown.
            delay(PAST_SETTLE_MS)
            queue.requestAhead(emptyList())
        } finally {
            releaseWrite.complete(Unit)
        }
        // Committed well before the new turn settles, 2 s after it began.
        assertTrue("saved", waitForCondition(1500) { !data.pageSaver.hasUnsavedEdits(pageId) })
        delay(200)
        assertFalse("render started while navigating", renders.tryReceive().isSuccess)
        assertEquals(Render(pageId, true, listOf(stroke.id)), nextRender())
    }

    @Test(timeout = 30000)
    fun partialSaveRendersTheCommittedPageAndRetriesTheFailedPage() = runBlocking {
        val ready = createLoadedPage()
        val waiting = createLoadedPage()
        val readyStroke = testStroke(ready)
        // Room rejects this write until the stroke points to an existing page.
        val waitingStroke = testStroke("missing-page")
        data.pageDataManager.addStrokes(ready, listOf(readyStroke))
        data.pageDataManager.addStrokes(waiting, listOf(waitingStroke))
        val queue = queue()
        queue.pageLeft(ready)
        queue.pageLeft(waiting)
        queue.requestAhead(listOf(waiting))

        assertEquals(Render(ready, true, listOf(readyStroke.id)), nextRender())
        assertTrue(data.storedStrokes(waiting).isEmpty())

        data.pageDataManager.addStrokes(waiting, listOf(waitingStroke.copy(pageId = waiting)))
        assertEquals(Render(waiting, true, listOf(waitingStroke.id)), nextRender())
    }

    @Test(timeout = 30000)
    fun onlyTheLatestNeighboursRenderAndTheyDoNotTriggerASave() = runBlocking {
        val obsolete = createLoadedPage()
        val current = createLoadedPage()
        val saver = spyk(data.pageSaver)
        val queue = queue(saver)
        queue.requestAhead(listOf(obsolete))
        queue.requestAhead(listOf(current))

        assertEquals(Render(current, true, emptyList()), nextRender())
        assertFalse("obsolete neighbour was discarded", renders.tryReceive().isSuccess)
        coVerify(exactly = 0) { saver.saveAll() }
    }
}
