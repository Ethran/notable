package com.ethran.notable.editor.drawing

import android.graphics.Canvas
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.createBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.testing.ScreenSizeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A background image is as wide as the page's sheet. */
@RunWith(AndroidJUnit4::class)
class BackgroundImageTest {

    // Held upright.
    @get:Rule
    val screen = ScreenSizeRule(400, 500)

    @Test
    fun onASheetPage_theImageEndsAtTheSheetsRightEdge() {
        assertEquals(300, imageRightEdge(SheetSize(300, 450)))
    }

    @Test
    fun onAnInfinitePage_theImageEndsAtTheScreensShortSide() {
        assertEquals(400, imageRightEdge(sheet = null))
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
