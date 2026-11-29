package com.ethran.notable.io

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.core.graphics.createBitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.PageSaver
import com.ethran.notable.data.db.AppDatabase
import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.Notebook
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.db.PageRepository
import com.ethran.notable.data.events.DefaultAppEventBus
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.testing.ScreenSizeRule
import com.ethran.notable.testing.TestDatabaseFactory
import com.ethran.notable.testing.createAppRepositoryForTest
import com.ethran.notable.testing.testStroke
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * A page with a sheet wider than the screen is exported whole: a slide imported on a device held
 * upright keeps the right side of its background.
 */
@RunWith(AndroidJUnit4::class)
class SheetExportTest {

    // Held upright, narrower than the sheet.
    @get:Rule
    val screen = ScreenSizeRule(1200, 1800)

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val image = File(context.cacheDir, "sheet-export-test.png")
    private val pdf = File(context.cacheDir, "sheet-export-test.pdf")
    private val wide = SheetSize(1800, 1012)
    private lateinit var db: AppDatabase
    private lateinit var renderer: PageContentRenderer

    @Before
    fun setUp() {
        db = TestDatabaseFactory.createInMemory(context)
        renderer = PageContentRenderer(context, PageRepository(db.pageDao()), createAppRepositoryForTest(context, db))
    }

    @After
    fun tearDown() {
        db.close()
        image.delete()
        pdf.delete()
    }

    @Test
    fun aWideSheet_isRenderedWhole_withItsBackgroundToTheRightEdge() = runBlocking {
        val pageId = seedPageWithBlackBackground(wide)

        val bitmap = renderer.renderPageBitmap(pageId, RenderTarget.Full)

        assertEquals(wide.width to wide.height, bitmap.width to bitmap.height)
        assertEquals(Color.BLACK, bitmap.getPixel(wide.width - 5, 10))
    }

    /** A thumbnail of a sheet page has the sheet's shape, the whole sheet in it. */
    @Test
    fun aThumbnailOfAWideSheet_isTheWholeSheet() = runBlocking {
        val pageId = seedPageWithBlackBackground(wide)

        val bitmap = renderer.renderPageBitmap(pageId, RenderTarget.Thumbnail(maxWidthPx = 180))

        assertEquals(180 to 101, bitmap.width to bitmap.height)
        assertEquals(Color.BLACK, bitmap.getPixel(175, 98))
    }

    /** What lies beside the sheet, such as ink written in its margins, is left out. */
    @Test
    fun aStrokeBesideTheSheet_isLeftOut() = runBlocking {
        val pageId = seedPageWithBlackBackground(wide)
        db.strokeDao().create(listOf(testStroke(pageId, x = wide.width + 300f, y = wide.height + 300f)))

        val bitmap = renderer.renderPageBitmap(pageId, RenderTarget.Full)

        assertEquals(wide.width to wide.height, bitmap.width to bitmap.height)
    }

    /**
     * A PDF page is whole points tall, so a little taller than a sheet that isn't: nothing beside the
     * sheet shows in that band. A 1800 x 1 sheet is a third of a point tall, on a page of one point.
     */
    @Test
    fun aPdfPageRoundedUp_showsNothingBelowTheSheet() = runBlocking {
        val pageId = seedPageWithBlackBackground(SheetSize(1800, 1))
        db.strokeDao().create(listOf(testStroke(pageId, x = 100f, y = 2f)))
        val engine = ExportEngine(
            context, createAppRepositoryForTest(context, db), PageRepository(db.pageDao()),
            BookRepository(db.notebookDao(), db.pageDao()), renderer, DefaultAppEventBus(),
            mockk<PageSaver>(relaxed = true), Dispatchers.IO, CoroutineScope(Dispatchers.IO),
        )
        val doc = PdfDocument()
        try {
            engine.writePageToPdfDocument(doc, pageId, 1)
            pdf.outputStream().use { doc.writeTo(it) }
        } finally {
            doc.close()
        }

        // Eight bitmap rows to the point: the sheet ends in row 2.
        val bitmap = PdfRenderer(ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer ->
            renderer.openPage(0).use { page ->
                assertEquals(1, page.height)
                createBitmap(page.width * 8, page.height * 8).apply {
                    eraseColor(Color.WHITE)
                    page.render(this, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
        }
        assertTrue("the sheet shows", (0 until bitmap.width).any { bitmap.getPixel(it, 0) != Color.WHITE })
        for (y in 3 until bitmap.height) {
            assertTrue("row $y is white", (0 until bitmap.width).all { bitmap.getPixel(it, y) == Color.WHITE })
        }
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
