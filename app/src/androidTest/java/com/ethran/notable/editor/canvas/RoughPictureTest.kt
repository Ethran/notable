package com.ethran.notable.editor.canvas

import android.graphics.Canvas
import android.graphics.Color
import androidx.core.graphics.createBitmap
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class RoughPictureTest {

    /** A grey that is shown in black and white would keep that, also in the next picture. */
    @Test
    fun onlyTheChangedAreasLoseTheirGreys() {
        val page = intArrayOf(
            Color.GRAY, Color.LTGRAY, Color.rgb(255, 137, 1), Color.WHITE, Color.BLACK, Color.GRAY
        )
        val source = createBitmap(page.size, 1).apply { setPixels(page, 0, page.size, 0, 0, page.size, 1) }
        val shown = createBitmap(page.size, 1)
        val canvas = Canvas(shown).apply { drawBitmap(source, 0f, 0f, null) }

        drawRough(canvas, source, listOf(ScreenArea(0, 0, 2, 1), ScreenArea(1, 0, 5, 1)))

        val pixels = IntArray(page.size).also { shown.getPixels(it, 0, it.size, 0, 0, it.size, 1) }
        assertArrayEquals(
            intArrayOf(Color.BLACK, Color.WHITE, Color.YELLOW, Color.WHITE, Color.BLACK, Color.GRAY), pixels
        )
    }
}
