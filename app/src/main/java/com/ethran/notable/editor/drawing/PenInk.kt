package com.ethran.notable.editor.drawing

import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import androidx.core.graphics.ColorUtils
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.editor.utils.Pen
import kotlin.math.hypot
import kotlin.math.pow

/**
 * PROTOTYPE. Live ink that can be drawn piece by piece: each piece is only the newest part of the stroke.
 * A fountain pen, about as the saved one looks; every other pen is a plain line. One thread at a time.
 */
class PenInk(pen: Pen, private val size: Float, color: Int) {
    private val path = Path()
    private val isFountain = pen == Pen.FOUNTAIN
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = if (isFountain) Paint.Style.FILL else Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = size
        if (pen == Pen.MARKER) {
            this.color = ColorUtils.setAlphaComponent(color, 102) // as strong as the saved one ([MarkerTint])
            blendMode = BlendMode.SRC
        }
    }

    private var started = false
    private var lastX = 0f
    private var lastY = 0f
    private var lastRadius = 0f

    /** Draws the whole stroke through [points] of the page. */
    fun drawAll(canvas: Canvas, points: List<StrokePoint>) {
        started = false
        drawPiece(canvas, points)
    }

    /** Continues the stroke through [points] of the page, and draws only that. */
    fun drawPiece(canvas: Canvas, points: List<StrokePoint>) {
        path.rewind()
        if (!isFountain && started) path.moveTo(lastX, lastY)
        for (point in points) {
            if (isFountain) addNib(point.x, point.y, point.pressure ?: 1f)
            else {
                if (!started) path.moveTo(point.x, point.y)
                path.lineTo(point.x, point.y)
            }
            started = true
            lastX = point.x
            lastY = point.y
        }
        canvas.drawPath(path, paint)
    }

    // A circle at each point, and a band to the one before. The width is that of saved strokes, measured at sizes 3 to 20.
    private fun addNib(x: Float, y: Float, pressure: Float) {
        val radius = ((size + 3f) * pressure.pow(0.6f) / 2).coerceAtLeast(0.5f)
        val length = hypot(x - lastX, y - lastY)
        if (started && length > 0f) {
            val nx = -(y - lastY) / length
            val ny = (x - lastX) / length
            path.moveTo(lastX + nx * lastRadius, lastY + ny * lastRadius)
            path.lineTo(lastX - nx * lastRadius, lastY - ny * lastRadius)
            path.lineTo(x - nx * radius, y - ny * radius)
            path.lineTo(x + nx * radius, y + ny * radius)
            path.close()
        }
        path.addCircle(x, y, radius, Path.Direction.CW)
        lastRadius = radius
    }
}
