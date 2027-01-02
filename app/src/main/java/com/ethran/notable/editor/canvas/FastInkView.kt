package com.ethran.notable.editor.canvas

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.SurfaceView
import android.os.SystemClock
import androidx.core.graphics.withSave
import androidx.graphics.lowlatency.CanvasFrontBufferedRenderer
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.drawing.PenInk
import io.shipbook.shipbooksdk.ShipBook

private val log = ShipBook.getLogger("InkAge")

/** PROTOTYPE. Measures the delay from the pen to the drawing of its ink. The screen comes after that. */
class InkAge(private val name: String) {
    private var count = 0
    private var sum = 0L
    private var most = 0L

    @Synchronized
    fun add(time: Long) {
        val age = SystemClock.uptimeMillis() - time
        count++
        sum += age
        most = maxOf(most, age)
    }

    @Synchronized
    fun report() {
        if (count > 0) log.i("$name: drawn $count times, ${sum / count} ms after the pen on average, $most ms at most")
        count = 0
        sum = 0
        most = 0
    }
}

/**
 * PROTOTYPE. A see-through layer above the page for live ink. It draws only the newest piece of a stroke,
 * into the buffer that is on the screen, without waiting for the next frame.
 */
@SuppressLint("ViewConstructor")
class FastInkView(context: Context) : SurfaceView(context), CanvasFrontBufferedRenderer.Callback<FastInkView.Piece> {
    /** The newest [points] of the page for [ink], the last of them from [time]. */
    class Piece(
        val ink: PenInk, val points: List<StrokePoint>, val viewport: PageViewport, val limit: Rect, val time: Long,
    )

    /** How old the newest point is when it is drawn. */
    val age = InkAge("fast preview")

    private var renderer: CanvasFrontBufferedRenderer<Piece>? = null

    init {
        setZOrderMediaOverlay(true)
        holder.setFormat(PixelFormat.TRANSLUCENT)
    }

    fun draw(piece: Piece) {
        renderer?.renderFrontBufferedLayer(piece)
    }

    fun clear() {
        renderer?.clear()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        renderer = CanvasFrontBufferedRenderer(this, this)
    }

    override fun onDetachedFromWindow() {
        renderer?.release(true)
        renderer = null
        super.onDetachedFromWindow()
    }

    // On the renderer's own thread, in the order of the pieces.
    override fun onDrawFrontBufferedLayer(canvas: Canvas, bufferWidth: Int, bufferHeight: Int, param: Piece) =
        canvas.withSave {
            age.add(param.time)
            val _ = clipRect(param.limit)
            scale(param.viewport.zoom, param.viewport.zoom)
            translate(-param.viewport.scroll.x, -param.viewport.scroll.y)
            param.ink.drawPiece(this, param.points)
        }

    // Nothing stays here: the finished stroke is on the page.
    override fun onDrawMultiBufferedLayer(canvas: Canvas, bufferWidth: Int, bufferHeight: Int, params: Collection<Piece>) = Unit
}
