package com.ethran.notable.io

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.AppDatabase
import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.db.PageRepository
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.utils.DeviceCompat
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.storedThumbnailWidth
import com.ethran.notable.testing.ScreenSizeRule
import com.ethran.notable.testing.TestDatabaseFactory
import com.ethran.notable.testing.TestNotebookSeeder
import com.ethran.notable.testing.createAppRepositoryForTest
import io.mockk.coEvery
import io.mockk.spyk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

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

    @Test
    fun fullWidthUpgradesTheSameCacheFileAndCardRequestsKeepIt() = runBlocking {
        val page = Page(sheet = SheetSize(1200, 1800))
        pageIds += page.id
        db.pageDao().create(page)
        val file = requireNotNull(thumbnailFile(context.cacheDir, page.id, thumbnailKeyOf(page, books)))

        assertEquals(ThumbnailResult.PUBLISHED, generator.ensureThumbnail(page.id))
        assertEquals(600, storedThumbnailWidth(file))

        assertEquals(ThumbnailResult.PUBLISHED, generator.ensureThumbnail(page.id, fullWidth = true))
        assertEquals(1200, storedThumbnailWidth(file))

        assertEquals(ThumbnailResult.CURRENT, generator.ensureThumbnail(page.id))
        assertEquals(1200, storedThumbnailWidth(file))
    }

    @Test(timeout = 60000)
    fun aCachedWebpIsReplacedByADecodablePngThatKeepsInkAndMarkerVisible() = runBlocking {
        val page = Page(sheet = SheetSize(1200, 1800))
        pageIds += page.id
        db.pageDao().create(page)
        db.strokeDao().create(listOf(
            horizontalStroke(page.id, y = 80f, Pen.BALLPEN, Color.RED),
            horizontalStroke(page.id, y = 160f, Pen.MARKER, Color.LTGRAY),
        ))

        val key = thumbnailKeyOf(pages.getById(page.id)!!, books)
        val legacy = File(thumbnailsDir(context.cacheDir), "${page.id}/${key.stem}.webp")
        legacy.parentFile!!.mkdirs()
        // The generator checks file existence by key; the legacy file's pixels are never read.
        legacy.createNewFile()

        assertNull("an old WebP is not a PNG cache hit", latestThumbnail(context.cacheDir, page.id))
        assertEquals(ThumbnailResult.PUBLISHED, generator.ensureThumbnail(page.id))
        assertFalse("the legacy file is removed after publishing", legacy.exists())
        val published = withContext(Dispatchers.IO) { checkNotNull(generator.thumbnail(page.id).value).file }
        val options = BitmapFactory.Options()
        val bitmap = checkNotNull(BitmapFactory.decodeFile(published.path, options)) { "Android could not decode the thumbnail" }
        try {
            assertEquals("image/png", options.outMimeType)
            val colour = DeviceCompat.isColorDevice()
            // The thumbnail is half scale. Sample interiors away from antialiased edges.
            assertEquals("paper", Color.WHITE, bitmap.getPixel(60, 120))
            assertEquals("red ink", if (colour) Color.RED else Color.rgb(102, 102, 102), bitmap.getPixel(60, 40))
            assertEquals(
                "default marker",
                if (colour) Color.rgb(235, 235, 235) else Color.rgb(221, 221, 221),
                bitmap.getPixel(60, 80),
            )
        } finally {
            bitmap.recycle()
        }
    }

    private fun horizontalStroke(pageId: String, y: Float, pen: Pen, colour: Int) = Stroke(
        size = 24f,
        pen = pen,
        color = colour,
        top = y - 12f,
        bottom = y + 12f,
        left = 28f,
        right = 212f,
        points = listOf(StrokePoint(40f, y), StrokePoint(120f, y), StrokePoint(200f, y)),
        pageId = pageId,
    )
}
