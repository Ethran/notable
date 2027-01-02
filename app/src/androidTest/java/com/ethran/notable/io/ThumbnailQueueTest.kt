package com.ethran.notable.io

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.PageEdit
import com.ethran.notable.data.PageSaver
import com.ethran.notable.data.db.Page
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.editor.PageView
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.add
import com.ethran.notable.testing.testStroke
import com.ethran.notable.testing.waitForCondition
import com.ethran.notable.ui.SnackState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// Longer than the queue's settle delay of 2 s.
private const val PAST_SETTLE_MS = 3000L

/**
 * The pages an editor leaves get a full-width thumbnail, once their edits are saved.
 *
 * The queue runs on a test dispatcher: its settle delay passes only when the test advances the
 * clock, and its save collector and worker run only when the test runs them. The saver and the
 * database run for real.
 */
@RunWith(AndroidJUnit4::class)
class ThumbnailQueueTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val queueDispatcher = StandardTestDispatcher()
    private val scheduler = queueDispatcher.scheduler
    private val scope = CoroutineScope(SupervisorJob() + queueDispatcher)
    private lateinit var data: PageDataTestHarness

    @Before
    fun setUp() {
        data = PageDataTestHarness(app)
    }

    @After
    fun tearDown() {
        scope.cancel()
        scheduler.advanceUntilIdle()
        data.close()
    }

    // Opens an editor view on [pageId], waits until the page is loaded, lets [edit] change it, and
    // closes the view and its scope, as closing the editor does.
    private suspend fun showAndClose(queue: ThumbnailQueue, pageId: String, edit: (PageView) -> Unit) {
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
            withContext(Dispatchers.Main) { edit(view) }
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

    // Counted as the worker asks, before the render reads the database.
    private val renderStarts = AtomicInteger()

    private fun queue(saver: PageSaver = data.pageSaver): ThumbnailQueue {
        val generator = mockk<ThumbnailGenerator>()
        coEvery { generator.ensureThumbnail(any(), any()) } coAnswers {
            renderStarts.incrementAndGet()
            val pageId = firstArg<String>()
            renders.send(Render(pageId, secondArg(), data.storedStrokes(pageId).map { it.id }))
            ThumbnailResult.CURRENT
        }
        return ThumbnailQueue(app, scope, queueDispatcher, generator, data.appEventBus, data.appRepository, saver)
    }

    // Runs the queue, advancing its clock as far as it waits, until it renders a page.
    private fun nextRender(): Render {
        val deadline = System.currentTimeMillis() + 10000
        while (System.currentTimeMillis() < deadline) {
            scheduler.advanceUntilIdle()
            renders.tryReceive().getOrNull()?.let { return it }
            Thread.sleep(10)
        }
        throw AssertionError("no render")
    }

    // Runs what the queue has to do now, without moving its clock, and checks it rendered nothing.
    private fun assertNoRenderStarted(message: String) {
        scheduler.runCurrent()
        assertEquals(message, 0, renderStarts.get())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun passSettleDelay() {
        scheduler.advanceTimeBy(PAST_SETTLE_MS.milliseconds)
        scheduler.runCurrent()
    }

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
            showAndClose(queue(), pageId) { it.applyEdit(PageEdit(added = PageContent(listOf(stroke)))) }
            withTimeout(10.seconds) { writeStarted.await() }
            passSettleDelay()
            assertNoRenderStarted("render started while the write was blocked")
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
        // The queue subscribed first, so its save signal is queued on its dispatcher once this has one.
        val saved = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { data.pageSaver.saves.first() }

        try {
            data.pageDataManager.add(stroke)
            queue.pageLeft(pageId)
            withTimeout(10.seconds) { writeStarted.await() }
            // The editor settles with the page unsaved; then another page is shown.
            passSettleDelay()
            assertNoRenderStarted("render started before the save")
            queue.requestAhead(emptyList())
        } finally {
            releaseWrite.complete(Unit)
        }
        withTimeout(10.seconds) { saved.await() }
        assertNoRenderStarted("render started while navigating")

        passSettleDelay()
        assertEquals(Render(pageId, true, listOf(stroke.id)), nextRender())
    }

    @Test(timeout = 30000)
    fun partialSaveRendersTheCommittedPageAndRetriesTheFailedPage() = runBlocking {
        val ready = createLoadedPage()
        val waiting = createLoadedPage()
        val readyStroke = testStroke(ready)
        val waitingStroke = testStroke(waiting)
        data.beforeStrokeWrite = { strokes -> if (waitingStroke in strokes) throw IOException("not now") }
        // In two edits: the pages of one are saved together or not at all.
        data.pageDataManager.add(readyStroke)
        data.pageDataManager.add(waitingStroke)
        val queue = queue()
        queue.pageLeft(ready)
        queue.pageLeft(waiting)
        queue.requestAhead(listOf(waiting))

        assertEquals(Render(ready, true, listOf(readyStroke.id)), nextRender())
        assertTrue(data.storedStrokes(waiting).isEmpty())

        data.beforeStrokeWrite = {}
        data.pageSaver.saveAll()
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
        scheduler.advanceUntilIdle()
        assertEquals("obsolete neighbour was discarded", 1, renderStarts.get())
        coVerify(exactly = 0) { saver.saveAll() }
    }
}
