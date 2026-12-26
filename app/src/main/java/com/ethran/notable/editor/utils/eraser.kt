package com.ethran.notable.editor.utils

import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import com.ethran.notable.data.Ink
import com.ethran.notable.data.InkEdit
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.toStrokePoints
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.state.History
import io.shipbook.shipbooksdk.Log
import java.util.Date
import java.util.UUID

enum class Eraser {
    PEN, SELECT, TRIM;

    val isLasso get() = this == SELECT || this == TRIM
}

const val SCRIBBLE_TO_ERASE_GRACE_PERIOD_MS = 150L
const val SCRIBBLE_INTERSECTION_THRESHOLD = 0.20f

/**
 * Width (px) of the pen-eraser swath: the diameter of the region [handleErase] actually deletes.
 * Shared so the native side-button eraser indicator (see PenDevice.kt, enableNativeEraser) is drawn
 * at exactly the size it erases.
 */
const val ERASER_SWATH_WIDTH = 30f

const val MINIMUM_SCRIBBLE_POINTS = 15


// Calculates total stroke length using Manhattan distance
private fun calculateStrokeLength(points: List<StrokePoint>): Float {
    var totalDistance = 0.0f
    for (i in 1 until points.size) {
        val dx = points[i].x - points[i - 1].x
        val dy = points[i].y - points[i - 1].y
        totalDistance += kotlin.math.abs(dx) + kotlin.math.abs(dy)
    }
    return totalDistance
}

// Counts the number of direction changes (sharp reversals) in a stroke
private fun calculateNumReversals(
    points: List<StrokePoint>, stepSize: Int = 10
): Int {
    var numReversals = 0
    for (i in 0 until points.size - 2 * stepSize step stepSize) {
        val p1 = points[i]
        val p2 = points[i + stepSize]
        val p3 = points[i + 2 * stepSize]
        val segment1 = SimplePointF(p2.x - p1.x, p2.y - p1.y)
        val segment2 = SimplePointF(p3.x - p2.x, p3.y - p2.y)
        val dotProduct = segment1.x * segment2.x + segment1.y * segment2.y
        // Reversal is detected when angle between segments > 90 degrees
        if (dotProduct < 0) {
            numReversals++
        }
    }
    return numReversals
}


// Filters strokes that significantly intersect with a given bounding box
private fun filterStrokesByIntersection(
    candidateStrokes: List<Stroke>,
    boundingBox: RectF,
    threshold: Float = SCRIBBLE_INTERSECTION_THRESHOLD
): List<Stroke> {
    return candidateStrokes.filter { stroke ->
        val strokeRect = strokeBounds(stroke)
        val intersection = RectF()

        if (intersection.setIntersect(strokeRect, boundingBox)) {
            val strokeArea = strokeRect.width() * strokeRect.height()
            val intersectionArea = intersection.width() * intersection.height()
            val intersectionRatio = if (strokeArea > 0) intersectionArea / strokeArea else 0f

            intersectionRatio >= threshold
        } else {
            false
        }
    }
}

// Erases strokes if touchPoints are "scribble", returns true if erased.
// returns null if not erased, dirty rectangle otherwise
fun handleScribbleToErase(
    page: PageView,
    touchPoints: List<StrokePoint>,
    history: History,
    pen: Pen,
    strokeSize: Float,
    color: Int,
    currentLastStrokeEndTime: Long,
    firstPointTime: Long
): Rect? {
    if (pen == Pen.MARKER) return null // do not erase with highlighter
    if (!GlobalAppSettings.current.scribbleToEraseEnabled) return null // scribble to erase is disabled
    if (touchPoints.size < MINIMUM_SCRIBBLE_POINTS) return null
    if (firstPointTime < currentLastStrokeEndTime + SCRIBBLE_TO_ERASE_GRACE_PERIOD_MS) return null // not enough time has passed since last stroke
    if (calculateNumReversals(touchPoints) < 2) return null

    val strokeLength = calculateStrokeLength(touchPoints)
    val boundingBox = calculateBoundingBox(touchPoints) { Pair(it.x, it.y) }
    val width = boundingBox.width()
    val height = boundingBox.height()
    if (width == 0f || height == 0f) return null

    // Require scribble to be long enough relative to bounding box
    val minLengthForScribble = (width + height) * 3
    if (strokeLength < minLengthForScribble) {
        Log.d("ScribbleToErase", "Stroke is too short, $strokeLength < $minLengthForScribble")
        return null
    }

    // calculate stroke width based on bounding box
    // bigger swinging in scribble = bigger bounding box => larger stroke size
    val minDim = kotlin.math.min(boundingBox.width(), boundingBox.height())
    val maxDim = kotlin.math.max(boundingBox.width(), boundingBox.height())
    val aspectRatio = if (minDim > 0) maxDim / minDim else 1f
    val scaleFactor = kotlin.math.min(1f + (aspectRatio - 1f) / 2f, 2f)
    val strokeSizeForDetection = minDim * 0.15f * scaleFactor


    val pages = page.shownPages
    val scribble = Ink(listOf(strokeThrough(page.currentPageId, touchPoints, strokeSize, color, pen)))
    val deletedStrokes = pages.under(pages.areaOf(scribble)).flatMap { (pageId, _) ->
        val onPage = pages.onto(pageId, scribble).strokes.single().points
        strokesScribbledOver(page.pageDataManager.getStrokes(pageId), onPage, strokeSizeForDetection)
    }

    // If strokes were found, remove them and update history
    if (deletedStrokes.isNotEmpty()) {
        // The scribble is a stroke like any other, erased together with what it crosses. Two steps, so
        // the first undo brings back both, and the second takes the scribble away again.
        val drawn = history.commitWithoutDrawing(InkEdit(added = scribble))
        // On the screen, as in handleErase. The caller adds the scribble's own track, so the firmware's
        // ink is cleared in the same post.
        return history.commit(InkEdit(removed = Ink(deletedStrokes) + drawn.added))
    }
    return null
}

/** Those of [strokes] that a scribble through [points] of the same page, [width] wide, goes over for the most part. */
private fun strokesScribbledOver(strokes: List<Stroke>, points: List<StrokePoint>, width: Float): List<Stroke> {
    // Get strokes that might intersect with the scribble path
    val path = pointsToPath(points.map { SimplePointF(it.x, it.y) })
    val outPath = Path()
    Paint().apply { this.strokeWidth = width }.getFillPath(path, outPath)
    val candidateStrokes = selectStrokesFromPath(strokes, outPath)

    // Filter intersecting strokes based on intersection ratio
    val expandedBoundingBox = calculateBoundingBox(points) { Pair(it.x, it.y) }.expandBy(width / 2)
    return filterStrokesByIntersection(candidateStrokes, expandedBoundingBox)
}


private fun eraserSwath(points: List<SimplePointF>): Path {
    val paint = Paint().apply {
        this.strokeWidth = ERASER_SWATH_WIDTH
        this.style = Paint.Style.STROKE
        this.strokeCap = Paint.Cap.ROUND
        this.strokeJoin = Paint.Join.ROUND
        this.isAntiAlias = true
    }
    return Path().also { paint.getFillPath(pointsToPath(points), it) }
}

/** Erases along [track], drawn on the screen, on every page with ink there. Returns the affected screen area. */
fun handleErase(
    page: PageView, history: History, track: List<SimplePointF>, eraser: Eraser
): Rect? {
    if (track.isEmpty()) return null
    // The pen eraser reaches beside its track.
    val area = trackBounds(track).inflate((ERASER_SWATH_WIDTH * page.zoom).toInt())
    val erased = page.shownPages.under(area).map { shown ->
        val strokes = page.pageDataManager.getStrokes(shown.pageId)
        val points = shown.toPage(track)
        when (eraser) {
            Eraser.TRIM -> trim(strokes, points)
            Eraser.SELECT -> InkEdit(removed = Ink(selectStrokesInLasso(strokes, points, LassoMode.TOUCH)))
            Eraser.PEN -> InkEdit(removed = Ink(selectStrokesFromPath(strokes, eraserSwath(points))))
        }
    }.fold(InkEdit(), InkEdit::plus)
    return if (erased.isEmpty) null else history.commit(erased)
}


// Removes only the ink inside the lasso; what is left of a stroke becomes new strokes.
private fun trim(strokes: List<Stroke>, lasso: List<SimplePointF>): InkEdit {
    if (lasso.size < 3) return InkEdit()
    val trimmed = mutableListOf<Stroke>()
    val pieces = mutableListOf<Stroke>()
    val index = Lasso(lasso)

    for (stroke in strokes) {
        if (!index.overlaps(stroke)) continue
        val side = index.sideOf(stroke)
        if (side == true) trimmed += stroke
        if (side != null) continue
        val cumulative = stroke.points.cumulativeDistances()
        val spans = splitByLasso(stroke.points, index, cumulative)
        if (spans.none { it.inside }) continue
        trimmed += stroke
        // Leave room for the round cap at each cut, keeping the original ends intact.
        val capInset = stroke.size / 2
        val total = cumulative.last()
        for (span in spans) {
            if (span.inside) continue
            val from = if (span.from > 0f) span.from + capInset else span.from
            val to = if (span.to < total) span.to - capInset else span.to
            if (to <= from) continue
            pieces += strokePiece(stroke, stroke.points.slicePath(from, to, cumulative))
        }
    }
    return InkEdit(removed = Ink(trimmed), added = Ink(pieces))
}

private fun strokePiece(stroke: Stroke, points: List<StrokePoint>): Stroke {
    val box = calculateBoundingBox(points) { Pair(it.x, it.y) }
    box.inset(-stroke.size, -stroke.size)
    return stroke.copy(
        id = UUID.randomUUID().toString(),
        points = points.toStrokePoints(),
        top = box.top,
        bottom = box.bottom,
        left = box.left,
        right = box.right,
        updatedAt = Date(),
    )
}


/** Erases every stroke of the page in focus. Returns the affected area of the screen. */
fun cleanAllStrokes(
    page: PageView, history: History
): Rect? {
    val deletedStrokes = page.strokes
    if (deletedStrokes.isEmpty()) return null
    return history.commit(InkEdit(removed = Ink(deletedStrokes)))
}