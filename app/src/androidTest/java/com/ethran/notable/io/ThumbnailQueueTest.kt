package com.ethran.notable.io

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.editor.PageView
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.TestNotebookSeeder
import com.ethran.notable.testing.testStroke
import com.ethran.notable.testing.waitForCondition
import com.ethran.notable.ui.SnackState
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.DomainError
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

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
        scope.cancel()
        data.close()
    }

    // Opens an editor view on [pageId], waits until the page is loaded, lets [edit] change it, and
    // closes the view and its scope, as closing the editor does.
    private fun showAndClose(queue: ThumbnailQueue, pageId: String, edit: (PageView) -> Unit = {}) {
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
        assertTrue(waitForCondition(5000) {
            view.isTransformationAllowed && data.pageDataManager.validatePageDataLoaded(pageId)
        })
        edit(view)
        view.disposeOldPage()
        viewScope.cancel()
    }

    @Test(timeout = 60000)
    fun pagesLeft_areRenderedAtFullWidth_onlyOnceTheirEditsAreSaved() = runBlocking {
        // Each render asked of the generator: the page, and whether at full width.
        val rendered = Channel<Pair<String, Boolean>>(Channel.UNLIMITED)
        val generator = mockk<ThumbnailGenerator>(relaxed = true)
        coEvery { generator.ensureThumbnail(any(), any()) } answers {
            rendered.trySend(firstArg<String>() to secondArg<Boolean>())
            ThumbnailResult.CURRENT
        }
        // The queue's own saves are seen apart from the saver's.
        val queueSaves = CompletableDeferred<Unit>()
        val saver = spyk(data.pageSaver)
        coEvery { saver.saveAll() } coAnswers { queueSaves.complete(Unit); callOriginal() }
        val queue = ThumbnailQueue(
            app, scope, Dispatchers.IO, generator, mockk(relaxed = true), data.appRepository, saver,
        )
        val (untouched, edited) = TestNotebookSeeder.seedNotebook(data.db, pageCount = 2, strokesPerPage = 5).pageIds
        // Every stroke write waits until released, whoever saves: the queue, or the saver on its own.
        val release = CompletableDeferred<Unit>()
        data.beforeStrokeWrite = { release.await() }
        val stroke = testStroke(edited, y = 300f)

        showAndClose(queue, untouched)
        showAndClose(queue, edited) { it.addStrokes(listOf(stroke)) }

        // The queue saves before it renders: once it starts saving, nothing is rendered yet.
        withTimeout(20000) { queueSaves.await() }
        val renders = mutableMapOf<String, Boolean>()
        while (true) {
            val (pageId, fullWidth) = rendered.tryReceive().getOrNull() ?: break
            renders[pageId] = fullWidth
        }
        assertFalse("rendered before its edit was saved", edited in renders)

        release.complete(Unit)
        withTimeout(20000) {
            while (edited !in renders) rendered.receive().let { (pageId, fullWidth) -> renders[pageId] = fullWidth }
        }
        assertEquals("pages left, at full width", mapOf(untouched to true, edited to true), renders)
        assertTrue("edit saved before the render", data.storedStrokes(edited).any { it.id == stroke.id })
    }

    @Test(timeout = 60000)
    fun pagesLeft_waitForTheNextSave_whenTheirSaveFails() = runBlocking {
        val rendered = Channel<String>(Channel.UNLIMITED)
        val generator = mockk<ThumbnailGenerator>(relaxed = true)
        coEvery { generator.ensureThumbnail(any(), any()) } answers {
            rendered.trySend(firstArg())
            ThumbnailResult.CURRENT
        }
        val queueSaves = AtomicInteger()
        val saver = spyk(data.pageSaver)
        coEvery { saver.saveAll() } coAnswers {
            if (queueSaves.incrementAndGet() == 1) AppResult.Error(DomainError.DatabaseError("test")) else callOriginal()
        }
        val queue = ThumbnailQueue(
            app, scope, Dispatchers.IO, generator, mockk(relaxed = true), data.appRepository, saver,
        )
        val edited = TestNotebookSeeder.seedNotebook(data.db, pageCount = 1, strokesPerPage = 5).pageIds.single()
        val stroke = testStroke(edited, y = 300f)

        showAndClose(queue, edited) { it.addStrokes(listOf(stroke)) }

        assertEquals(edited, withTimeout(30000) { rendered.receive() })
        // Saved by the queue's next try, or by the saver on its own meanwhile.
        assertTrue("rendered only once its edit is saved", data.storedStrokes(edited).any { it.id == stroke.id })
    }

    @Test(timeout = 60000)
    fun pagesSaved_areRendered_whenAnotherPagesSaveFails() = runBlocking {
        val rendered = Channel<String>(Channel.UNLIMITED)
        val generator = mockk<ThumbnailGenerator>(relaxed = true)
        coEvery { generator.ensureThumbnail(any(), any()) } answers {
            rendered.trySend(firstArg())
            ThumbnailResult.CURRENT
        }
        val saver = spyk(data.pageSaver)
        // Every edit is written, but the save reports a failure (of some other page).
        coEvery { saver.saveAll() } coAnswers {
            callOriginal()
            AppResult.Error(DomainError.DatabaseError("test"))
        }
        val queue = ThumbnailQueue(
            app, scope, Dispatchers.IO, generator, mockk(relaxed = true), data.appRepository, saver,
        )
        val edited = TestNotebookSeeder.seedNotebook(data.db, pageCount = 1, strokesPerPage = 5).pageIds.single()
        val stroke = testStroke(edited, y = 300f)

        showAndClose(queue, edited) { it.addStrokes(listOf(stroke)) }

        assertEquals(edited, withTimeout(30000) { rendered.receive() })
        assertTrue("edit saved", data.storedStrokes(edited).any { it.id == stroke.id })
    }
}
