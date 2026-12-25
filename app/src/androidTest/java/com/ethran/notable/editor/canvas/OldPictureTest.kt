package com.ethran.notable.editor.canvas

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import androidx.core.graphics.createBitmap
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class OldPictureTest {
    private val nearlyWhite = Color.rgb(255, 255, 254)
    private val nearlyBlack = Color.rgb(1, 0, 0)

    /** One row of pixels. */
    private fun picture(vararg colors: Int): Bitmap =
        createBitmap(colors.size, 1).apply { setPixels(colors, 0, colors.size, 0, 0, colors.size, 1) }

    private fun pixels(picture: Bitmap) =
        IntArray(picture.width).also { picture.getPixels(it, 0, it.size, 0, 0, it.size, 1) }

    /** On a panel in black and white, anything else that changed would come out wrong. */
    @Test
    fun onlyPureWhiteAndBlackAreNewInARoughPicture() {
        val ink = Color.BLACK
        val old = OldPicture()
        val page = picture(ink, ink, ink, ink, ink, Color.WHITE)
        // Two changes, the second over a part of the first.
        old.keep(page, Rect(1, 0, 4, 1))
        page.setPixels(intArrayOf(Color.GREEN, Color.GREEN, Color.GREEN), 0, 3, 1, 0, 3, 1)
        old.keep(page, Rect(3, 0, 6, 1))
        val now = picture(Color.GREEN, Color.WHITE, nearlyWhite, Color.GRAY, nearlyBlack, Color.BLACK)

        val shown = now.copy(Bitmap.Config.ARGB_8888, true)
        old.drawRough(Canvas(shown), now)
        // The first pixel has not changed since the picture was kept.
        assertArrayEquals(intArrayOf(Color.GREEN, Color.WHITE, ink, ink, ink, Color.BLACK), pixels(shown))
    }

    /** The panel draws only what changes: a grey in this picture would never get its shade in the next one. */
    @Test
    fun whatIsNewHasNoGreysInARoughPicture() {
        val old = OldPicture()
        val page = picture(Color.GRAY, Color.DKGRAY, Color.rgb(255, 127, 0), Color.GRAY, Color.GRAY)
        old.markNew(Rect(0, 0, 4, 1))
        old.keep(page, Rect(3, 0, 5, 1)) // part of what is new changes, before it was ever shown

        val shown = page.copy(Bitmap.Config.ARGB_8888, true)
        old.drawRough(Canvas(shown), page)
        assertArrayEquals(intArrayOf(Color.WHITE, Color.BLACK, Color.RED, Color.WHITE, Color.GRAY), pixels(shown))
    }
}
