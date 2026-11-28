package com.ethran.notable.editor.drawing

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.createBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.testing.SheetPageViews
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** A background image, such as a PDF page, is as wide as the page's sheet. */
@RunWith(AndroidJUnit4::class)
class BackgroundWidthTest {

    private val screen = SCREEN_WIDTH to SCREEN_HEIGHT

    @Before
    fun setScreen() {
        // Held upright.
        SCREEN_WIDTH = 400
        SCREEN_HEIGHT = 500
    }

    @After
    fun restoreScreen() {
        SCREEN_WIDTH = screen.first
        SCREEN_HEIGHT = screen.second
    }

    @Test
    fun onASheetPage_theImageEndsAtTheSheetsRightEdge() {
        assertEquals(300, imageRightEdge(SheetSize(300, 450)))
    }

    @Test
    fun onAnInfinitePage_theImageEndsAtTheScreensShortSide() {
        assertEquals(400, imageRightEdge(sheet = null))
    }

    /**
     * A PDF page is rendered for the width its page's sheet stores, here wider than either side of
     * this screen, as on a page made on a bigger screen.
     */
    @Test
    fun aPdfPage_isRenderedForItsSheetsWidth_notThisScreens() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pdf = File(context.cacheDir, "wide.pdf")
        val document = PdfDocument()
        try {
            document.finishPage(document.startPage(PdfDocument.PageInfo.Builder(300, 200, 1).create()))
            pdf.outputStream().use { document.writeTo(it) }
        } finally {
            document.close()
        }
        SheetPageViews(context).use { views ->
            val page = Page(sheet = SheetSize(700, 467), background = pdf.path, backgroundType = BackgroundType.Pdf(0).key)
            views.data.db.pageDao().create(page)
            views.open(page.id, 500, 400)
            val background = views.data.pageDataManager.getBackground(page.id)
            assertNotNull(background.bitmap)
            assertTrue("rendered ${background.renderWidth} wide", background.renderWidth >= 700)
        }
        pdf.delete()
    }

    /** A repeating image thinner than a pixel once scaled still tiles the page, and ends. */
    @Test(timeout = 10_000)
    fun aThinRepeatingImage_tilesThePage() {
        val image = createBitmap(1000, 1).apply { eraseColor(Color.BLACK) }
        val page = createBitmap(600, 600)
        drawTemplate(
            Canvas(page), BackgroundType.ImageRepeating, "image.png", SheetSize(300, 450),
            Offset.Zero, image, repeat = true,
        )
        assertEquals(Color.BLACK, page.getPixel(100, 500))
    }

    /** Where a black image background drawn on a white page stops, along a row near its top. */
    private fun imageRightEdge(sheet: SheetSize?): Int {
        val image = createBitmap(10, 10).apply { eraseColor(Color.BLACK) }
        val page = createBitmap(600, 600)
        drawTemplate(
            Canvas(page), BackgroundType.Image, "image.png", sheet,
            Offset.Zero, image,
        )
        return (0 until page.width).first { page.getPixel(it, 50) == Color.WHITE }
    }
}
