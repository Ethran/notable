package com.ethran.notable.io

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.AppDatabase
import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.PageRepository
import com.ethran.notable.testing.ScreenSizeRule
import com.ethran.notable.testing.TestDatabaseFactory
import com.ethran.notable.testing.TestNotebookSeeder
import com.ethran.notable.testing.createAppRepositoryForTest
import io.mockk.coEvery
import io.mockk.spyk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A thumbnail is shown only for the page as it still is once it is put in place: a page edited or
 * deleted while it renders shows nothing out of date.
 */
@RunWith(AndroidJUnit4::class)
class ThumbnailGeneratorTest {

    @get:Rule
    val screen = ScreenSizeRule(1200, 1800)

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var pages: PageRepository
    private lateinit var books: BookRepository
    private lateinit var renderer: PageContentRenderer
    private lateinit var generator: ThumbnailGenerator
    private val pageIds = mutableListOf<String>()

    @Before
    fun setUp() {
        db = TestDatabaseFactory.createInMemory(context)
        pages = PageRepository(db.pageDao())
        books = BookRepository(db.notebookDao(), db.pageDao())
        renderer = spyk(PageContentRenderer(context, pages, createAppRepositoryForTest(context, db)))
        generator = ThumbnailGenerator(context, renderer, pages, books, Dispatchers.IO)
    }

    @After
    fun tearDown() {
        pageIds.forEach { deleteThumbnails(context.cacheDir, it) }
        db.close()
    }

    private suspend fun seedPage(): String =
        TestNotebookSeeder.seedNotebook(db, pageCount = 1, strokesPerPage = 5).pageIds.single().also { pageIds += it }

    // Runs [during] once, while the first render is under way.
    private fun duringFirstRender(during: suspend () -> Unit) {
        var first = true
        coEvery { renderer.renderPageBitmap(any(), any(), any()) } coAnswers {
            if (first) {
                first = false
                during()
            }
            callOriginal()
        }
    }

    @Test(timeout = 60000)
    fun aPageEditedWhileItRenders_isRenderedAgain_andOnlyTheNewRenderShown() = runBlocking {
        val pageId = seedPage()
        duringFirstRender { pages.touchUpdatedAt(pageId) }

        assertEquals(ThumbnailResult.SUPERSEDED, generator.ensureThumbnail(pageId))
        assertNull("the render of the old content is not shown", generator.thumbnail(pageId).value)

        assertEquals(ThumbnailResult.PUBLISHED, generator.ensureThumbnail(pageId))
        val current = thumbnailFile(context.cacheDir, pageId, thumbnailKeyOf(pages.getById(pageId)!!, books))
        assertEquals(current, generator.thumbnail(pageId).value?.file)
        assertEquals(listOf(current), thumbnailFolders(context.cacheDir).single { it.name == pageId }.listFiles()!!.toList())
    }

    @Test(timeout = 60000)
    fun aPageDeletedWhileItRenders_leavesNoThumbnail() = runBlocking {
        val pageId = seedPage()
        duringFirstRender { db.pageDao().delete(pageId) }

        assertEquals(ThumbnailResult.PAGE_GONE, generator.ensureThumbnail(pageId))
        assertNull(generator.thumbnail(pageId).value)
        assertNull(latestThumbnail(context.cacheDir, pageId))
    }
}
