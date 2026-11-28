package com.ethran.notable.io

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.core.graphics.createBitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.datastore.A4_WIDTH
import com.ethran.notable.data.db.AppDatabase
import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.Notebook
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.db.PageRepository
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.testing.TestDatabaseFactory
import com.ethran.notable.testing.createAppRepositoryForTest
import com.ethran.notable.testing.testStroke
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * A page with a sheet wider than the screen is exported whole: a slide imported on a device held
 * upright keeps the right side of its background.
 */
@RunWith(AndroidJUnit4::class)
class SheetExportTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val screen = SCREEN_WIDTH to SCREEN_HEIGHT
    private val image = File(context.cacheDir, "sheet-export-test.png")
    private val wide = SheetSize(1800, 1012)
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        // Held upright, narrower than the sheet.
        SCREEN_WIDTH = 1200
        SCREEN_HEIGHT = 1800
        db = TestDatabaseFactory.createInMemory(context)
    }

    @After
    fun tearDown() {
        db.close()
        image.delete()
        SCREEN_WIDTH = screen.first
        SCREEN_HEIGHT = screen.second
    }

    @Test
    fun aWideSheet_isRenderedWhole_withItsBackgroundToTheRightEdge() = runBlocking {
        val pageId = seedPageWithBlackBackground(wide)
        val renderer = PageContentRenderer(context, PageRepository(db.pageDao()), createAppRepositoryForTest(context, db))

        val bitmap = renderer.renderPageBitmap(pageId, RenderTarget.Full)

        assertEquals(wide.width to wide.height, bitmap.width to bitmap.height)
        assertEquals(Color.BLACK, bitmap.getPixel(wide.width - 5, 10))
    }

    /** A thumbnail of a sheet page has the sheet's shape, the whole sheet in it. */
    @Test
    fun aThumbnailOfAWideSheet_isTheWholeSheet() = runBlocking {
        val pageId = seedPageWithBlackBackground(wide)
        val renderer = PageContentRenderer(context, PageRepository(db.pageDao()), createAppRepositoryForTest(context, db))

        val bitmap = renderer.renderPageBitmap(pageId, RenderTarget.Thumbnail(maxWidthPx = 180))

        assertEquals(180 to 101, bitmap.width to bitmap.height)
        assertEquals(Color.BLACK, bitmap.getPixel(175, 98))
    }

    /** What lies beside the sheet, such as ink written in its margins, is left out. */
    @Test
    fun aStrokeBesideTheSheet_isLeftOut() = runBlocking {
        val pageId = seedPageWithBlackBackground(wide)
        db.strokeDao().create(listOf(testStroke(pageId, x = wide.width + 300f, y = wide.height + 300f)))
        val renderer = PageContentRenderer(context, PageRepository(db.pageDao()), createAppRepositoryForTest(context, db))

        val bitmap = renderer.renderPageBitmap(pageId, RenderTarget.Full)

        assertEquals(wide.width to wide.height, bitmap.width to bitmap.height)
    }

    @Test
    fun aSheet_spansThePdfPagesWidth() {
        assertEquals(A4_WIDTH.toFloat(), wide.width * pdfExportScale(wide), 0.01f)
    }

    /** A page of [sheet] in a notebook, with a black image as its background. */
    private suspend fun seedPageWithBlackBackground(sheet: SheetSize): String {
        image.outputStream().use {
            createBitmap(18, 10).apply { eraseColor(Color.BLACK) }.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        val books = BookRepository(db.notebookDao(), db.pageDao())
        val book = Notebook()
        books.createEmpty(book)
        val page = Page(
            notebookId = book.id, sheet = sheet,
            background = image.path, backgroundType = BackgroundType.Image.key,
        )
        db.pageDao().create(page)
        books.addPage(book.id, page.id)
        return page.id
    }
}
