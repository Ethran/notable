package com.ethran.notable.editor.canvas

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import androidx.annotation.MainThread
import androidx.core.graphics.createBitmap
import com.ethran.notable.editor.utils.EpdRefreshArbiter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

/** How thick a line is, how far it is to the next one, and how far they move from picture to picture. */
internal const val LINE_PX = 10
private const val DISTANCE_PX = 40
private const val STEP_PX = 2

/** The steps until each line has passed its part of the page, and a little of the next one's. */
internal const val WIPE_STEPS = (DISTANCE_PX + 2 * LINE_PX) / STEP_PX

/** Fast refresh shows a picture in this time. */
private const val STEP_MS = 26L

/** How long the page has to rest before the lines come. */
private const val QUIET_MS = 250L

/** How long fast refresh stays on after the last line. If it ends sooner, the lines stay as stripes. */
private const val SETTLE_MS = 250L

/**
 * Thin black lines that pass over the paper once a page has stopped moving, and take away the ghosts it
 * has left. A ghost goes where the panel drives a pixel to black and back, and it drives only what
 * changes. A full refresh does that to all pixels at once, which is a flash.
 *
 * The lines need fast refresh, so the pen is off meanwhile ([stop] when it comes near).
 *
 * @param showPage shows the page once more: the lines are drawn on it ([draw]).
 */
@MainThread
class GhostWiper(private val scope: CoroutineScope, private val showPage: () -> Unit) {
    private var wipe: Job? = null
    private var restsFrom = 0L

    /** How far the lines are, from 1 to [WIPE_STEPS]. Otherwise there are none. */
    private var step = 0

    /** Where the page is pure white. Greys and colours would come back as black or white. */
    private var paper: Bitmap? = null
    private val black = Paint().apply { color = Color.BLACK }
    private val line = Rect()

    /** The page has moved: the lines come once it rests. */
    fun pageMoved() {
        restsFrom = SystemClock.uptimeMillis() + QUIET_MS
        step = 0
        paper = null
        if (wipe?.isActive == true) return
        // Undispatched, or a scope that ends at once would leave fast refresh on.
        wipe = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val refresh = EpdRefreshArbiter.acquire("ghosts")
            try {
                passLines()
            } finally {
                refresh.release()
            }
        }
    }

    /** Takes the lines off the page. The end of fast refresh shows it as it is. */
    fun stop() {
        step = 0
        paper = null
        wipe?.cancel()
    }

    private suspend fun passLines() {
        while (step <= WIPE_STEPS) {
            val rest = restsFrom - SystemClock.uptimeMillis()
            if (rest > 0) {
                delay(rest.milliseconds)
                continue
            }
            step++
            showPage()
            delay((if (step <= WIPE_STEPS) STEP_MS else SETTLE_MS).milliseconds)
        }
        paper = null
    }

    /** Draws the lines of this moment over [page] on [canvas]. */
    fun draw(canvas: Canvas, page: Bitmap) {
        if (step !in 1..WIPE_STEPS) return
        val white = paper ?: createBitmap(page.width, page.height, Bitmap.Config.ALPHA_8).also {
            Canvas(it).drawBitmap(page, 0f, 0f, onlyWhite)
            paper = it
        }
        for (top in lineTops(step, page.height)) {
            line.set(0, top, page.width, top + LINE_PX)
            canvas.drawBitmap(white, line, line, black)
        }
    }
}

/** The top of each line in [step] on a page of [height] pixels. The first one comes in from above. */
internal fun lineTops(step: Int, height: Int): IntProgression =
    step * STEP_PX - LINE_PX until height step DISTANCE_PX
