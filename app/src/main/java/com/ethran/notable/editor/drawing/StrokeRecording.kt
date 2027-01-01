package com.ethran.notable.editor.drawing

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.Picture
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.toOffset
import androidx.core.graphics.createBitmap
import androidx.core.graphics.record
import androidx.core.graphics.withTranslation
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.utils.offsetStroke
import com.ethran.notable.editor.utils.takeTopLeftCornel
import com.ethran.notable.utils.onFailure
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

// A Picture can't tell its size, so it is estimated: a fixed part, even for a dot, and the outline.
// Measured with real handwriting of the fountain pen on a Note Air 4C: 20 KB for an average stroke,
// and 4 KB once it is merged.
// The pixels of a texture are counted instead, one byte each.
private const val BYTES_PER_STROKE = 1_000L
private const val BYTES_PER_POINT = 130L
private const val SAVED_BY_MERGING = 5

/**
 * What a pen drew for a stroke, to draw it again without running the pen, also after it was moved.
 * It holds shapes, sharp at every zoom. A textured pen draws pixels anyway: those are kept as one
 * bitmap, in a twentieth of the memory of the many small ones that the pen stamps.
 */
internal class StrokeRecording private constructor(
    private val look: Int,
    // From the stroke's corner to the picture's, which is on a whole pixel: at a fraction of one,
    // the edges of the stroke would be shaded differently.
    private val inset: Offset,
    private val picture: Picture,
    // What [merged] works on; null once it is done, and if the stroke can't be merged.
    private val shapes: PenShapes?,
    /** About how much memory this takes. */
    val bytes: Int,
    compared: Stroke?,
) {
    // The stroke compared last. Strokes never change, so its points aren't read again at every draw.
    @Volatile
    private var compared = WeakReference(compared)

    /** Whether [stroke] still looks as recorded, wherever it lies now. */
    fun shows(stroke: Stroke): Boolean {
        if (compared.get() === stroke) return true
        val same = look == stroke.look()
        if (same) compared = WeakReference(stroke)
        return same
    }

    /** Draws [stroke], which this [shows], as [StrokeRenderer.drawStroke] does. */
    fun draw(canvas: Canvas, stroke: Stroke, offset: Offset) =
        canvas.withTranslation(stroke.left + inset.x + offset.x, stroke.top + inset.y + offset.y) {
            drawPicture(picture)
        }

    /**
     * This recording with its pen's many overlapping shapes merged into one. It looks the same, takes
     * a fifth of the memory and is drawn about four times as fast. Null if there is nothing to merge or
     * Android fails to. Takes longer than the pen itself, so not for the main thread.
     */
    fun merged(): StrokeRecording? {
        val merged = shapes?.merged() ?: return null
        return StrokeRecording(
            look, inset,
            picture = Picture().record(picture.width, picture.height) { merged.draw(this) },
            shapes = null,
            bytes = bytes / SAVED_BY_MERGING,
            compared = compared.get(),
        )
    }

    companion object {
        /**
         * Runs the pen for [stroke] and records what it draws. Returns null if the pen fails or there
         * is no memory for a texture.
         */
        fun record(stroke: Stroke, penRenderer: StrokeRenderer): StrokeRecording? {
            val area = inkBounds(stroke)
            val corner = area.takeTopLeftCornel().toOffset()
            // See-through shapes are darker where they overlap, which merging would lose.
            // Moved to the corner first: far from it, coordinates are too coarse to merge shapes.
            val shapes = if (Color.alpha(stroke.color) < 255 || stroke.pen.isTextured) null
            else penRenderer.shapesOf(offsetStroke(stroke, -corner))?.let { PenShapes(it, stroke.color) }
            val picture = Picture().record(area.width(), area.height()) {
                if (stroke.pen.isTextured) {
                    // Where the ink is, one byte per pixel. The paint adds the stroke's full colour.
                    val texture = try {
                        createBitmap(area.width(), area.height(), Bitmap.Config.ALPHA_8)
                    } catch (_: OutOfMemoryError) {
                        return null
                    }
                    penRenderer.drawStroke(Canvas(texture), stroke, -corner).onFailure { return null }
                    // Zoomed without smoothing, like the bitmaps of the pen.
                    val paint = Paint().apply { color = stroke.color; isFilterBitmap = false }
                    drawBitmap(texture, 0f, 0f, paint)
                } else if (shapes != null) {
                    shapes.draw(this)
                } else {
                    penRenderer.drawStroke(this, stroke, -corner).onFailure { return null }
                }
            }
            val inset = Offset(corner.x - stroke.left, corner.y - stroke.top)
            return StrokeRecording(stroke.look(), inset, picture, shapes, bytesFor(stroke).toInt(), stroke)
        }

        /** About how much memory a recording of [stroke] takes. */
        fun bytesFor(stroke: Stroke): Long = BYTES_PER_STROKE +
            if (stroke.pen.isTextured) inkBounds(stroke).let { it.width().toLong() * it.height() }
            else BYTES_PER_POINT * stroke.points.size
    }
}

/** The shapes that make up a stroke ([StrokeRenderer.shapesOf]). Each path holds many, one for each point. */
private class PenShapes(private val paths: List<Path>, private val color: Int) {

    fun draw(canvas: Canvas) {
        val paint = Paint().also { it.color = color }
        for (path in paths) canvas.drawPath(path, paint)
    }

    /** All shapes as one, or null if Android can't work it out. */
    fun merged(): PenShapes? {
        val parts = paths.flatMap { it.contours() }
        if (parts.isEmpty()) return null
        return union(parts)?.let { PenShapes(listOf(it), color) }
    }

    // In halves, because merging all at once is slower and fails for some strokes. The result has a
    // fill type of its own, so it can't be added to another path: loops would be filled in.
    private fun union(parts: List<Path>): Path? {
        if (parts.size == 1) return parts.single()
        val middle = parts.size / 2
        val first = union(parts.subList(0, middle)) ?: return null
        val second = union(parts.subList(middle, parts.size)) ?: return null
        return first.takeIf { it.op(second, Path.Op.UNION) }
    }

    private fun Path.contours(): List<Path> = buildList {
        val measure = PathMeasure(this@contours, false)
        do {
            val contour = Path()
            if (measure.getSegment(0f, measure.length, contour, true)) add(contour)
        } while (measure.nextContour())
    }
}

/**
 * A hash of all that a pen draws this stroke from, except its place: the points are measured from its
 * corner. In whole pixels, because a move changes the last digits of the coordinates.
 *
 * Some strokes get another hash although they look the same, and the pen runs once more for them:
 * - Few moved strokes: hardly any within a page, 3 of 100 after a move by 12,000 pixels. A coordinate
 *   near the middle between two pixels can round the other way after the move.
 * - Strokes written since their page was loaded, when it is loaded again. The database stores their
 *   points less exactly.
 */
private fun Stroke.look(): Int {
    var hash = 31 * (31 * pen.hashCode() + size.hashCode()) + color
    for (i in points.indices) {
        hash = 31 * hash + (points.x(i) - left).roundToInt()
        hash = 31 * hash + (points.y(i) - top).roundToInt()
        hash = 31 * hash + points.pressureOrOne(i).hashCode()
        hash = 31 * hash + points.tiltXOrZero(i)
        hash = 31 * hash + points.tiltYOrZero(i)
    }
    return hash
}
