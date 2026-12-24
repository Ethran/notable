package com.ethran.notable.editor.canvas

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect

/**
 * What the page showed where it has changed since. A picture in black and white needs it: whatever is
 * grey or coloured on the page now has to stay as it was, or the panel makes it black or white.
 */
internal class OldPicture {
    private var bitmap: Bitmap? = null
    private val area = Rect()

    val isEmpty get() = bitmap == null

    /** [page] is about to change in [changing]. Where it has changed before, the first picture stays. */
    fun keep(page: Bitmap, changing: Rect) {
        val all = Rect(changing).apply { union(area) }
        val copy = Bitmap.createBitmap(page, all.left, all.top, all.width(), all.height())
        bitmap?.let {
            Canvas(copy).drawBitmap(it, (area.left - all.left).toFloat(), (area.top - all.top).toFloat(), null)
        }
        bitmap = copy
        area.set(all)
    }

    /** Draws this over [page] on [canvas], and over it what is pure white or black on [page]. */
    fun drawRough(canvas: Canvas, page: Bitmap) {
        canvas.drawBitmap(bitmap ?: return, null, area, null)
        canvas.drawBitmap(page, area, area, onlyWhite)
        canvas.drawBitmap(page, area, area, onlyBlack)
    }

    fun drop() {
        bitmap = null
        area.setEmpty()
    }
}

private val onlyWhite = paintOpaqueWhere(factor = 255f, offset = -255f * (3 * 255 - 1))
private val onlyBlack = paintOpaqueWhere(factor = -255f, offset = 255f)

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
