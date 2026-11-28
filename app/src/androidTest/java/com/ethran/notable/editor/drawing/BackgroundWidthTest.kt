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
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.io.loadBackgroundBitmap
import org.junit.After
import org.junit.Assert.assertEquals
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
     * Each PDF page is rendered as wide as it's drawn: a wide page across the screen's long side
     * (500), an upright one across its short side (400). The renderer oversamples both alike.
     */
    @Test
    fun pdfPages_areRenderedAsWideAsTheyAreDrawn() {
        val pdf = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "pages.pdf")
        val document = PdfDocument()
        try {
            for ((i, size) in listOf(300 to 200, 200 to 300).withIndex()) {
                val info = PdfDocument.PageInfo.Builder(size.first, size.second, i + 1).create()
                document.finishPage(document.startPage(info))
            }
            pdf.outputStream().use { document.writeTo(it) }
        } finally {
            document.close()
        }
        val wide = loadBackgroundBitmap(pdf.path, 0, scale = 1f)!!.width
        val upright = loadBackgroundBitmap(pdf.path, 1, scale = 1f)!!.width
        pdf.delete()
        assertEquals("wide $wide, upright $upright", 500f / 400f, wide.toFloat() / upright, 0.01f)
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
