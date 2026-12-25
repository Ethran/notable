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
import com.ethran.notable.data.model.SheetLayout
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
 * upright keeps the right side of its background. An infinite page, for comparison, is its content,
 * at least the screen held upright, whichever way the device is held.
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

        val bitmap = renderer.renderPageBitmap(pageId, RenderTarget.Thumbnail(width = 180))

        assertEquals(180 to 101, bitmap.width to bitmap.height)
        assertEquals(Color.BLACK, bitmap.getPixel(175, 98))
    }

    /**
     * A thumbnail of an infinite page is one screen held upright, at the screen's scale, however far
     * right the ink reaches: ink far off to the side doesn't shrink what is near.
     */
    @Test
    fun aThumbnailOfAnInfinitePage_isOneScreen_whateverTheInkBeside() = runBlocking {
        val pageId = seedPage(sheet = null)
        // 100 to 140 across, 100 to 108 down; and far to the right.
        db.strokeDao().create(listOf(testStroke(pageId, x = 100f, y = 100f), testStroke(pageId, x = 2900f, y = 100f)))

        val bitmap = renderer.renderPageBitmap(pageId, RenderTarget.Thumbnail(width = 600))

        assertEquals(600 to 900, bitmap.width to bitmap.height)
        // At half scale: 50 to 70 across, 50 to 54 down.
        val ink = (50..70).any { x -> (50..54).any { y -> bitmap.getPixel(x, y).let { Color.alpha(it) > 128 && Color.red(it) < 128 } } }
        assertTrue("near ink at the screen's scale", ink)
    }

    /** What lies beside the sheet, such as ink written in its margins, is left out. */
    @Test
    fun aStrokeBesideTheSheet_isLeftOut() = runBlocking {
        val pageId = seedPageWithBlackBackground(wide)
        db.strokeDao().create(listOf(testStroke(pageId, x = wide.width + 300f, y = wide.height + 300f)))

        val bitmap = renderer.renderPageBitmap(pageId, RenderTarget.Full)

        assertEquals(wide.width to wide.height, bitmap.width to bitmap.height)
    }

    @Test
    fun aStrokeBelowTheSheetsHeight_isExported_onTheSheetsItReaches_ifEndless() = runBlocking {
        val endless = seedPage(wide.copy(layout = SheetLayout.ENDLESS))
        val paged = seedPage(wide)
        for (pageId in listOf(endless, paged)) {
            db.strokeDao().create(listOf(testStroke(pageId, x = 100f, y = wide.height * 2 + 300f)))
        }

        val bitmap = renderer.renderPageBitmap(endless, RenderTarget.Full)
        assertEquals(wide.width to wide.height * 3, bitmap.width to bitmap.height)
        val rows = wide.height * 2 + 298..wide.height * 2 + 310
        assertTrue("the stroke is drawn", (98..142).any { x -> rows.any { y -> bitmap.getPixel(x, y) != Color.WHITE } })

        val sheetOnly = renderer.renderPageBitmap(paged, RenderTarget.Full)
        assertEquals(wide.width to wide.height, sheetOnly.width to sheetOnly.height)
    }

    /** An infinite page exports the same whichever way the device is held: as the screen upright. */
    @Test
    fun anInfinitePage_exportsTheSame_heldEitherWay() = runBlocking {
        val pageId = seedPage(sheet = null)
        val upright = renderer.renderPageBitmap(pageId, RenderTarget.Full).let { it.width to it.height }

        screen.set(1800, 1200)
        val sideways = renderer.renderPageBitmap(pageId, RenderTarget.Full).let { it.width to it.height }

        assertEquals(1200 to 1800, upright)
        assertEquals(upright, sideways)
    }

    /**
     * The PDF writer: ink on an infinite page beyond the screen's short side is on the PDF page held
     * either way, as the page widens to its content; an A4 sheet is one PDF page.
     */
    @Test
    fun thePdfWriter_keepsWideInk_andWritesAnA4SheetAsOnePage_anEndlessOneAPagePerSheet() = runBlocking {
        val infinite = seedPage(sheet = null)
        // 1,500 to 1,540 across, 100 to 108 down; with the 50-pixel border the page is 1,590 wide.
        db.strokeDao().create(listOf(testStroke(infinite, x = 1500f, y = 100f)))
        val a4 = seedPage(SheetSize(1404, 1987))
        val engine = ExportEngine(
            context, createAppRepositoryForTest(context, db), PageRepository(db.pageDao()),
            BookRepository(db.notebookDao(), db.pageDao()), renderer, DefaultAppEventBus(),
            mockk<PageSaver>(relaxed = true), Dispatchers.IO, CoroutineScope(Dispatchers.IO),
        )

        for ((width, height) in listOf(1200 to 1800, 1800 to 1200)) {
            screen.set(width, height)
            writePdf { engine.writePageToPdfDocument(it, infinite, 1) }
            PdfRenderer(ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)).use { pages ->
                pages.openPage(0).use { page ->
                    val bitmap = createBitmap(page.width, page.height).apply { eraseColor(Color.WHITE) }
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val toPdf = page.width / 1590f
                    val ink = (1495 * toPdf).toInt()..(1545 * toPdf).toInt() + 1
                    val rows = (95 * toPdf).toInt()..(113 * toPdf).toInt() + 1
                    assertTrue("held $width x $height", ink.any { x -> rows.any { y -> bitmap.getPixel(x, y) != Color.WHITE } })
                }
            }
        }

        writePdf { engine.writePageToPdfDocument(it, a4, 1) }
        PdfRenderer(ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)).use {
            assertEquals(1, it.pageCount)
        }

        // Ink on the second sheet: one page if single, two if endless.
        val endlessA4 = seedPage(SheetSize(1404, 1987, SheetLayout.ENDLESS))
        for (pageId in listOf(a4, endlessA4)) {
            db.strokeDao().create(listOf(testStroke(pageId, x = 100f, y = 1987f + 500f)))
        }
        for ((pageId, pages) in listOf(a4 to 1, endlessA4 to 2)) {
            writePdf { engine.writePageToPdfDocument(it, pageId, 1) }
            PdfRenderer(ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)).use {
                assertEquals(pages, it.pageCount)
                it.openPage(pages - 1).use { page -> assertEquals(842, page.height) }
            }
        }
    }

    private suspend fun writePdf(write: suspend (PdfDocument) -> Unit) {
        val doc = PdfDocument()
        try {
            write(doc)
            pdf.outputStream().use { doc.writeTo(it) }
        } finally {
            doc.close()
        }
    }

    /** A page of [sheet] in a notebook, with a black image as its background. */
    private suspend fun seedPageWithBlackBackground(sheet: SheetSize): String {
        image.outputStream().use {
            createBitmap(18, 10).apply { eraseColor(Color.BLACK) }.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        return seedPage(sheet, background = image.path, backgroundType = BackgroundType.Image)
    }

    /** A page of [sheet] (null: infinite) in a notebook. */
    private suspend fun seedPage(
        sheet: SheetSize?,
        background: String = "blank",
        backgroundType: BackgroundType = BackgroundType.Native,
    ): String {
        val books = BookRepository(db.notebookDao(), db.pageDao())
        val book = Notebook()
        books.createEmpty(book)
        val page = Page(
            notebookId = book.id, sheet = sheet,
            background = background, backgroundType = backgroundType.key,
        )
        db.pageDao().create(page)
        books.addPage(book.id, page.id)
        return page.id
    }
}
