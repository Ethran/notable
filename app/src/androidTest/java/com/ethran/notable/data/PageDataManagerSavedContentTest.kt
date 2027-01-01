package com.ethran.notable.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.Page
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.TestNotebookSeeder
import com.ethran.notable.testing.add
import com.ethran.notable.testing.rows
import com.ethran.notable.testing.testStroke
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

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

        pageDataManager.add(pageId, testStroke(pageId))
        assertNull("an edit not saved", pageDataManager.savedContent(record(pageId)))

        data.pageSaver.saveAll()
        val saved = pageDataManager.savedContent(record(pageId))
        assertNotNull("saved", saved)
        assertEquals(data.storedStrokes(pageId).rows(), saved!!.strokes.rows())

        // A sync writes the page behind the cache's back.
        data.db.strokeDao().upsert(listOf(testStroke(pageId, y = 900f)))
        data.appRepository.pageRepository.touchUpdatedAt(pageId, System.currentTimeMillis() + 60_000)
        assertNull("written elsewhere", pageDataManager.savedContent(record(pageId)))

        pageDataManager.add(pageId, testStroke(pageId, y = 400f))
        data.pageSaver.saveAll()
        assertNull("saved over a write from elsewhere", pageDataManager.savedContent(record(pageId)))

        assertTrue(pageDataManager.removePage(pageId))
        pageDataManager.requestPageLoadJoin(pageId)
        val reloaded = pageDataManager.savedContent(record(pageId))
        assertNotNull("loaded again", reloaded)
        assertEquals(data.storedStrokes(pageId).rows(), reloaded!!.strokes.rows())
    }
}
