package com.ethran.notable.editor.canvas

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Shader
import androidx.core.graphics.createBitmap
import kotlin.random.Random

/**
 * Black dots that fade ghosts out. A ghost goes where the panel drives a pixel to black and back, and
 * it drives only what changes. A full refresh does that to all at once: a flash. Here every white
 * pixel gets its turn in one of [FADE_STEPS] steps, so the paper is only a little darker meanwhile.
 */
internal class FadeDots {
    /** Where the page is pure white. Greys and colours would come back as black or white. */
    private var white: Bitmap? = null
    private val paint = Paint()

    /** Draws the dots of [step] over [page] on [canvas]. */
    fun draw(canvas: Canvas, page: Bitmap, step: Int) {
        val mask = white ?: createBitmap(page.width, page.height, Bitmap.Config.ALPHA_8).also {
            Canvas(it).drawBitmap(page, 0f, 0f, onlyWhite)
            white = it
        }
        paint.shader = BitmapShader(tile(order[step]), Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        canvas.drawBitmap(mask, 0f, 0f, paint)
    }

    /** The page is shown without dots: it may change now. */
    fun drop() {
        white = null
    }

    /**
     * Every 16th pixel, 4 px from the next: this pattern needs [FADE_STEPS] to be 16. Its slant lights
     * all colours of a colour panel alike.
     */
    private fun tile(turn: Int): Bitmap {
        val dots = IntArray(FADE_STEPS * FADE_STEPS) { i ->
            if ((i % FADE_STEPS + 4 * (i / FADE_STEPS)) % FADE_STEPS == turn) Color.BLACK else Color.TRANSPARENT
        }
        return Bitmap.createBitmap(dots, FADE_STEPS, FADE_STEPS, Bitmap.Config.ARGB_8888)
    }

    /** Scattered, or the dots would seem to crawl over the page. */
    private val order = (0 until FADE_STEPS).shuffled(Random(1))
}
