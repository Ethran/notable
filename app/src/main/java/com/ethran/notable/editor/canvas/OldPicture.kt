package com.ethran.notable.editor.canvas

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import androidx.core.graphics.createBitmap

/**
 * What the page showed where it has changed since. A picture in black and white needs it: whatever is
 * grey or coloured on the page now has to stay as it was, or the panel makes it black or white. That
 * would last, as the panel draws only what changes: the same grey in the next picture does not.
 */
internal class OldPicture {
    private var bitmap: Bitmap? = null
    private val area = Rect()

    /** Where all of the page is new to the panel: another page, or what the pen has written. */
    private val new = Rect()

    val isEmpty get() = bitmap == null && new.isEmpty

    fun markNew(area: Rect) = new.union(area)

    /** [page] is about to change in [changing]. Where it has changed before, the first picture stays. */
    fun keep(page: Bitmap, changing: Rect) {
        val all = Rect(changing).apply { union(area) }
        val copy = createBitmap(all.width(), all.height())
        with(Canvas(copy)) {
            translate(-all.left.toFloat(), -all.top.toFloat())
            drawBitmap(page, 0f, 0f, null)
            drawBitmap(page, new, new, pureColours)
            bitmap?.let { drawBitmap(it, null, area, null) }
        }
        bitmap = copy
        area.set(all)
    }

    /** Draws this over [page] on [canvas], and over it what is pure white or black on [page]. */
    fun drawRough(canvas: Canvas, page: Bitmap) {
        canvas.drawBitmap(page, new, new, pureColours)
        canvas.drawBitmap(bitmap ?: return, null, area, null)
        canvas.drawBitmap(page, area, area, onlyWhite)
        canvas.drawBitmap(page, area, area, onlyBlack)
    }

    fun drop() {
        bitmap = null
        area.setEmpty()
        new.setEmpty()
    }
}

internal val onlyWhite = paintOpaqueWhere(factor = 255f, offset = -255f * (3 * 255 - 1))
private val onlyBlack = paintOpaqueWhere(factor = -255f, offset = 255f)

/** Paints red, green and blue each at full strength or not at all, like the firmware's ink. */
private val pureColours = Paint().apply {
    colorFilter = ColorMatrixColorFilter(
        floatArrayOf(
            255f, 0f, 0f, 0f, -255f * 127,
            0f, 255f, 0f, 0f, -255f * 127,
            0f, 0f, 255f, 0f, -255f * 127,
            0f, 0f, 0f, 1f, 0f,
        )
    )
}

/** Paints a pixel in its own colour, as opaque as [factor] * (red + green + blue) + [offset], from 0 to 255. */
private fun paintOpaqueWhere(factor: Float, offset: Float) = Paint().apply {
    colorFilter = ColorMatrixColorFilter(
        floatArrayOf(
            1f, 0f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f, 0f,
            factor, factor, factor, 0f, offset,
        )
    )
}
