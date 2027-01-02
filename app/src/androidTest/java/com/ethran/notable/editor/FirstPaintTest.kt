package com.ethran.notable.editor

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.createBitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.utils.writeThumbnail
import com.ethran.notable.io.PageContentRenderer
import com.ethran.notable.io.ThumbnailGenerator
import com.ethran.notable.io.ThumbnailQueue
import com.ethran.notable.io.ThumbnailResult
import com.ethran.notable.io.thumbnailFile
import com.ethran.notable.io.thumbnailKeyFor
import com.ethran.notable.testing.NeedsAndroid
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.ScreenSizeRule
import com.ethran.notable.testing.add
import com.ethran.notable.testing.testStroke
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.Date

@RunWith(AndroidJUnit4::class)
class FirstPaintTest {
    @get:Rule
    val screen = ScreenSizeRule(160, 240)

    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val cache = Files.createTempDirectory(app.cacheDir.toPath(), "first-paint").toFile()
    private val context = object : ContextWrapper(app) {
        override fun getCacheDir(): File = cache
    }
    private val data = PageDataTestHarness(context)
    private val repo = data.appRepository
    private val realRenderer = PageContentRenderer(context, repo.pageRepository, repo)
    private val renderer = spyk(realRenderer)
    private val generator = ThumbnailGenerator(context, renderer, repo.pageRepository, repo.bookRepository, data.pageDataManager, Dispatchers.IO)
    private val queue = mockk<ThumbnailQueue>().apply {
        every { shownThumbnail(any()) } answers { generator.thumbnail(firstArg()).value }
    }
    private val firstPaint = FirstPaint(context, data.pageDataManager, thumbnailQueue = { queue })

    @After
    fun tearDown() {
        data.close()
        cache.deleteRecursively()
    }

    @Test
    fun onlyTheCurrentThumbnailIsPaintedAtTheScrolledAndZoomedPosition() {
        val page = Page(sheet = SheetSize(80, 80), updatedAt = Date(200))
        val viewport = PageViewport(scroll = Offset(10f, 5f), zoom = 2f)
        writeInkThumbnail(page.copy(updatedAt = Date(100)))

        assertEquals("stale ink must not flash", Color.WHITE, paintPixel(page, viewport, 25, 35))

        writeInkThumbnail(page)
        assertEquals("ink at the transformed position", Color.BLACK, paintPixel(page, viewport, 25, 35))
        assertEquals("left of the transformed ink", Color.WHITE, paintPixel(page, viewport, 14, 35))
        assertEquals("above the transformed ink", Color.WHITE, paintPixel(page, viewport, 51, 25))
    }

    @Test
    fun aRecordReadWithUnsavedEditsDoesNotShowItsThumbnailEvenOnceSaved() = runBlocking {
        val page = Page(sheet = SheetSize(80, 80))
        data.db.pageDao().create(page)
        writeInkThumbnail(page)
        assertEquals(Color.BLACK, paintPixel(page, PageViewport(), 30, 30))

        // The harness's saver is not started, so the edit stays unsaved until saveAll below.
        data.pageDataManager.requestPageLoadJoin(page.id)
        data.pageDataManager.add(page.id, testStroke(page.id))
        // As PageView reads them: the unsaved state, then the record, before the save commits.
        val edited = data.pageDataManager.hasUnsavedEdits(page.id)
        val record = checkNotNull(data.pageDataManager.getPageRecord(page.id))
        data.pageSaver.saveAll()
        assertFalse("saved", data.pageDataManager.hasUnsavedEdits(page.id))
        assertEquals("the edit may have removed this ink", Color.WHITE,
            paintPixel(record, PageViewport(), 30, 30, edited))
    }

    @Test
    fun aPreviewOfAWideSheetIsTheFrameThePageOpensWith() = runBlocking {
        val page = Page(sheet = SheetSize(80, 40))
        writeInkThumbnail(page)
        // The sheet is 40 x 20 px at this zoom, from the view's left edge.
        val viewport = PageViewport(scroll = Offset(20f, 0f), zoom = 0.5f)
        val preview = firstPaint.firstBitmap(OpenPage(page.id, page), viewport, 100, 100, edited = false)
        try {
            assertEquals("ink, stretched with the sheet", Color.BLACK, preview.getPixel(5, 7))
            assertEquals("the sheet beside it", Color.WHITE, preview.getPixel(25, 7))
            val below = IntArray(100 * 70).also { preview.getPixels(it, 0, 100, 0, 30, 100, 70) }
            assertTrue("strips below the sheet", below.any { it != Color.WHITE })
            assertTrue("what the page opens with", paint(page, viewport) { sameAs(preview) })
        } finally {
            preview.recycle()
        }
    }

    @NeedsAndroid("the app's pictures")
    @Test
    fun aRepeatingBackgroundFillsTheViewBelowTheThumbnailWhenZoomedOut() {
        val background = BackgroundType.ImageRepeating
        val page = Page(background = BackgroundType.BUILT_IN_IMAGE, backgroundType = background.key)
        val viewport = PageViewport(zoom = 0.5f)
        // The thumbnail covers one screen, 80 px of the view at this zoom; the row is below it.
        val withoutThumbnail = paintRow(page, viewport, 95)
        assertTrue("the background is drawn", withoutThumbnail.any { it != Color.WHITE })

        writeInkThumbnail(page, background)
        assertEquals(withoutThumbnail.toList(), paintRow(page, viewport, 95).toList())
    }

    @NeedsAndroid("a PDF writer")
    @Test
    fun anObservedPdfChangeRegeneratesTheThumbnailAtTheSamePath() = runBlocking {
        val pdf = File(cache, "background.pdf")
        val document = PdfDocument()
        try {
            val pdfPage = document.startPage(PdfDocument.PageInfo.Builder(80, 80, 1).create())
            pdfPage.canvas.drawColor(Color.BLACK)
            document.finishPage(pdfPage)
            pdf.outputStream().use(document::writeTo)
        } finally {
            document.close()
        }
        val background = BackgroundType.Pdf(0)
        val page = Page(sheet = SheetSize(80, 80), background = pdf.path, backgroundType = background.key)
        data.db.pageDao().create(page)
        writeInkThumbnail(page, background)
        assertEquals(Color.BLACK, paintPixel(page, PageViewport(), 30, 30))

        // A notification can invalidate the PDF even if the filename key's metadata matches.
        data.pageDataManager.dropBackgroundsOf(setOf(pdf.path))
        assertEquals("thumbnail predates the PDF change", Color.WHITE, paintPixel(page, PageViewport(), 30, 30))

        var firstRender = true
        coEvery { renderer.renderPageBitmap(any(), any(), any()) } coAnswers {
            val bitmap = realRenderer.renderPageBitmap(firstArg(), secondArg(), thirdArg())
            if (firstRender) {
                firstRender = false
                data.pageDataManager.dropBackgroundsOf(setOf(pdf.path))
            }
            bitmap
        }
        assertEquals("a render started before invalidation is discarded", ThumbnailResult.SUPERSEDED, generator.ensureThumbnail(page.id))
        assertEquals(ThumbnailResult.PUBLISHED, generator.ensureThumbnail(page.id))
        assertEquals("fresh PDF background now showing", Color.BLACK, paintPixel(page, PageViewport(), 30, 30))
        assertEquals(ThumbnailResult.CURRENT, generator.ensureThumbnail(page.id))
    }

    private fun writeInkThumbnail(page: Page, background: BackgroundType = BackgroundType.Native): File {
        val file = requireNotNull(thumbnailFile(cache, page.id, thumbnailKeyFor(page, background)))
        val bitmap = createBitmap(40, 40)
        try {
            bitmap.eraseColor(Color.WHITE)
            Canvas(bitmap).drawRect(10f, 10f, 20f, 20f, Paint().apply { color = Color.BLACK })
            assertTrue(writeThumbnail(bitmap, file))
        } finally {
            bitmap.recycle()
        }
        return file
    }

    private fun paintPixel(page: Page, viewport: PageViewport, x: Int, y: Int, edited: Boolean = false): Int =
        paint(page, viewport, edited) { getPixel(x, y) }

    private fun paintRow(page: Page, viewport: PageViewport, y: Int): IntArray =
        paint(page, viewport) { IntArray(width).also { getPixels(it, 0, width, 0, y, width, 1) } }

    private fun <T> paint(page: Page, viewport: PageViewport, edited: Boolean = false, read: Bitmap.() -> T): T {
        val bitmap = createBitmap(100, 100)
        return try {
            firstPaint.drawFirst(Canvas(bitmap), OpenPage(page.id, page), viewport, edited)
            bitmap.read()
        } finally {
            bitmap.recycle()
        }
    }
}
