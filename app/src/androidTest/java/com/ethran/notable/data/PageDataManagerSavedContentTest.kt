package com.ethran.notable.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.Page
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.TestNotebookSeeder
import com.ethran.notable.testing.rows
import com.ethran.notable.testing.testStroke
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * A page in memory serves as its saved content only while it matches the page's updatedAt with
 * nothing unsaved: not after a write from elsewhere (a sync), not even after the next save.
 */
@RunWith(AndroidJUnit4::class)
class PageDataManagerSavedContentTest {

    private lateinit var data: PageDataTestHarness
    private val pageDataManager get() = data.pageDataManager

    @Before
    fun setUp() {
        data = PageDataTestHarness(ApplicationProvider.getApplicationContext())
    }

    @After
    fun tearDown() {
        data.close()
    }

    private suspend fun record(pageId: String): Page = data.appRepository.pageRepository.getById(pageId)!!

    @Test(timeout = 30000)
    fun savedContent_followsSaves_butNotWritesFromElsewhere() = runBlocking {
        val pageId = TestNotebookSeeder.seedNotebook(data.db, pageCount = 1, strokesPerPage = 5).pageIds.single()
        pageDataManager.requestPageLoadJoin(pageId)
        assertNotNull("loaded", pageDataManager.savedContent(record(pageId)))

        pageDataManager.addStrokes(pageId, listOf(testStroke(pageId)))
        assertNull("an edit not saved", pageDataManager.savedContent(record(pageId)))

        data.pageSaver.saveAll()
        val saved = pageDataManager.savedContent(record(pageId))
        assertNotNull("saved", saved)
        assertEquals(data.storedStrokes(pageId).rows(), saved!!.strokes.rows())

        // A sync writes the page behind the cache's back.
        data.db.strokeDao().upsert(listOf(testStroke(pageId, y = 900f)))
        data.appRepository.pageRepository.touchUpdatedAt(pageId, System.currentTimeMillis() + 60_000)
        assertNull("written elsewhere", pageDataManager.savedContent(record(pageId)))

        pageDataManager.addStrokes(pageId, listOf(testStroke(pageId, y = 400f)))
        data.pageSaver.saveAll()
        assertNull("saved over a write from elsewhere", pageDataManager.savedContent(record(pageId)))

        assertTrue(pageDataManager.removePage(pageId))
        pageDataManager.requestPageLoadJoin(pageId)
        val reloaded = pageDataManager.savedContent(record(pageId))
        assertNotNull("loaded again", reloaded)
        assertEquals(data.storedStrokes(pageId).rows(), reloaded!!.strokes.rows())
    }

    @Test(timeout = 30000)
    fun aLoadThatReadBeforeASameTimestampDownloadCannotSupplySavedContent() = runBlocking {
        val pageId = TestNotebookSeeder.seedNotebook(data.db, pageCount = 1).pageIds.single()
        val page = record(pageId)
        val read = CompletableDeferred<Unit>()
        val resumeLoad = CompletableDeferred<Unit>()
        data.afterPageRead = {
            data.afterPageRead = {}
            read.complete(Unit)
            resumeLoad.await()
        }
        val load = async { pageDataManager.requestPageLoadJoin(pageId) }
        try {
            withTimeout(5.seconds) { read.await() }
            data.appRepository.replaceDownloadedPage(page, listOf(testStroke(pageId)), emptyList())
        } finally {
            resumeLoad.complete(Unit)
        }
        load.await()

        assertNull(pageDataManager.savedContent(record(pageId)))
        assertTrue(pageDataManager.removePage(pageId))
        pageDataManager.requestPageLoadJoin(pageId)
        assertEquals(data.storedStrokes(pageId).rows(), pageDataManager.savedContent(record(pageId))?.strokes?.rows())
    }
}
