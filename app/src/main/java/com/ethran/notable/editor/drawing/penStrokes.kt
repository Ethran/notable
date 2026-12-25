package com.ethran.notable.editor.drawing

import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.StrokePoints
import io.shipbook.shipbooksdk.ShipBook
import kotlin.math.roundToInt

private val penStrokesLog = ShipBook.getLogger("PenStrokesLog")


fun drawBallPenStroke(
    canvas: Canvas, paint: Paint, strokeSize: Float, points: StrokePoints
) {
    val copyPaint = Paint(paint).apply {
        this.strokeWidth = strokeSize
        this.style = Paint.Style.STROKE
        this.strokeCap = Paint.Cap.ROUND
        this.strokeJoin = Paint.Join.ROUND

        this.isAntiAlias = true
    }

    try {
        canvas.drawPath(strokePath(points), copyPaint)
    } catch (e: Exception) {
        penStrokesLog.e("Exception during draw", e)
    }
}

/** The line through [points], as the ballpoint and the marker draw it. */
private fun strokePath(points: StrokePoints): Path {
    val path = Path()
    path.moveTo(points.xs[0], points.ys[0])
    // The first step goes to the first point itself, so that a stroke of one point shows as a dot.
    for (i in points.indices) {
        val previous = maxOf(i - 1, 0)
        path.quadTo(points.xs[previous], points.ys[previous], points.xs[i], points.ys[i])
    }
    return path
}

val eraserPaint = Paint().apply {
    style = Paint.Style.STROKE
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
    color = Color.BLACK
    xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
    isAntiAlias = false
}
private val reusablePath = Path()
fun drawEraserStroke(canvas: Canvas, points: List<StrokePoint>, strokeSize: Float) {
    eraserPaint.strokeWidth = strokeSize

    reusablePath.reset()
    if (points.isEmpty()) return

    val prePoint = PointF(points[0].x, points[0].y)
    reusablePath.moveTo(prePoint.x, prePoint.y)

    for (i in 1 until points.size) {
        val point = points[i]
        reusablePath.quadTo(prePoint.x, prePoint.y, point.x, point.y)
        prePoint.x = point.x
        prePoint.y = point.y
    }

    try {
        canvas.drawPath(reusablePath, eraserPaint)
    } catch (e: Exception) {
        penStrokesLog.e("Exception during draw", e)
    }
}


// The thumbnail palette also uses this calculation in JVM tests. A separate object lets it run
// without initializing the Android Paint and Path properties in this file.
internal object MarkerTint {
    private const val MARKER_STRENGTH = 0.4f

    /** The opaque shade of [colour] mixed with white. */
    fun forColour(colour: Int): Int {
        fun channel(shift: Int) = (255 + ((colour shr shift and 0xFF) - 255) * MARKER_STRENGTH).roundToInt() shl shift
        return (0xFF shl 24) or channel(16) or channel(8) or channel(0)
    }
}

/**
 * A highlighter band, drawn opaque in a light shade of its colour with [BlendMode.DARKEN]: each
 * channel keeps the darker of the band and what is under it. So the band tints the page, ink
 * under it stays as dark as it was, and a band drawn over the same colour does not get darker.
 */
fun drawMarkerStroke(
    canvas: Canvas, paint: Paint, strokeSize: Float, points: StrokePoints
) {
    val copyPaint = Paint(paint).apply {
        this.strokeWidth = strokeSize
        this.style = Paint.Style.STROKE
        this.strokeCap = Paint.Cap.ROUND
        this.strokeJoin = Paint.Join.ROUND
        this.isAntiAlias = true
        this.color = MarkerTint.forColour(paint.color)
        this.blendMode = BlendMode.DARKEN
    }

    canvas.drawPath(strokePath(points), copyPaint)
}

val selectPaint = Paint().apply {
    strokeWidth = 5f
    style = Paint.Style.STROKE
    pathEffect = DashPathEffect(floatArrayOf(20f, 10f), 0f)
    isAntiAlias = true
    color = Color.GRAY
}
