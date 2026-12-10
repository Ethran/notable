package com.ethran.notable.editor

import android.content.Context
import android.content.ContextWrapper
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
import com.ethran.notable.io.thumbnailFile
import com.ethran.notable.io.thumbnailKeyFor
import com.ethran.notable.testing.PageDataTestHarness
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.Date

@RunWith(AndroidJUnit4::class)
class FirstPaintTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val cache = Files.createTempDirectory(app.cacheDir.toPath(), "first-paint").toFile()
    private val context = object : ContextWrapper(app) {
        override fun getCacheDir(): File = cache
    }
    private val data = PageDataTestHarness(context)
    private val firstPaint = FirstPaint(context, data.pageDataManager)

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
    fun aPdfChangeHidesOldInkUntilTheThumbnailIsRefreshed() {
        val pdf = File(cache, "background.pdf")
        val document = PdfDocument()
        try {
            document.finishPage(document.startPage(PdfDocument.PageInfo.Builder(80, 80, 1).create()))
            pdf.outputStream().use(document::writeTo)
        } finally {
            document.close()
        }
        val background = BackgroundType.Pdf(0)
        val page = Page(sheet = SheetSize(80, 80), background = pdf.path, backgroundType = background.key)
        val file = writeInkThumbnail(page, background)
        val now = System.currentTimeMillis()
        assertTrue(file.setLastModified(now - 10_000))
        assertEquals(Color.BLACK, paintPixel(page, PageViewport(), 30, 30))

        // A notification can invalidate the PDF even if the filename key's metadata matches.
        data.pageDataManager.dropBackgroundsOf(setOf(pdf.path))
        assertEquals("thumbnail predates the PDF change", Color.WHITE, paintPixel(page, PageViewport(), 30, 30))

        writeInkThumbnail(page, background)
        assertTrue(file.setLastModified(now + 10_000))
        assertEquals("thumbnail written after the change", Color.BLACK, paintPixel(page, PageViewport(), 30, 30))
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

    private fun paintPixel(page: Page, viewport: PageViewport, x: Int, y: Int): Int {
        val bitmap = createBitmap(100, 100)
        return try {
            firstPaint.drawFirst(Canvas(bitmap), OpenPage(page.id, page), viewport)
            bitmap.getPixel(x, y)
        } finally {
            bitmap.recycle()
        }
    }
}
