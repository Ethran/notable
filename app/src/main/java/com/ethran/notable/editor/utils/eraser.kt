package com.ethran.notable.editor.utils

import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.MAX_PRESSURE_NORMALIZED
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.toStrokePoints
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.drawing.inkBounds
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.state.Operation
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


    // Get strokes that might intersect with the scribble path
    val path = pointsToPath(touchPoints.map { SimplePointF(it.x, it.y) })
    val outPath = Path()
    Paint().apply { this.strokeWidth = strokeSizeForDetection }.getFillPath(path, outPath)
    val candidateStrokes = selectStrokesFromPath(page.strokes, outPath)


    // Filter intersecting strokes based on intersection ratio
    val expandedBoundingBox = boundingBox.expandBy(strokeSizeForDetection / 2)
    val deletedStrokes = filterStrokesByIntersection(candidateStrokes, expandedBoundingBox)

    // If strokes were found, remove them and update history
    if (deletedStrokes.isNotEmpty()) {
        val deletedStrokeIds = deletedStrokes.map { it.id }
        page.removeStrokes(deletedStrokeIds)

        // Build the scribble as a real stroke (not added to the page — the net visible result is
        // still "everything gone") so undo can bring it back. Two history blocks make undo staged:
        //   undo #1 (top block)    → re-add the erased strokes AND the scribble
        //   undo #2 (older block)  → remove the scribble again (leaving just the erased strokes)
        // Pushed older-first because undo pops the most-recent block first.
        val scribbleBox = calculateBoundingBox(touchPoints) { Pair(it.x, it.y) }
        scribbleBox.inset(-strokeSize, -strokeSize)
        val scribbleStroke = Stroke(
            size = strokeSize,
            pen = pen,
            pageId = page.currentPageId,
            top = scribbleBox.top,
            bottom = scribbleBox.bottom,
            left = scribbleBox.left,
            right = scribbleBox.right,
            points = touchPoints.toStrokePoints(),
            color = color,
            // Pressure is normalized to [0,1] at capture (TouchPoint.toStrokePoint).
            maxPressure = MAX_PRESSURE_NORMALIZED
        )
        history.addOperationsToHistory(page.currentPageId, listOf(Operation.DeleteStroke(listOf(scribbleStroke.id))))
        history.addOperationsToHistory(page.currentPageId, listOf(Operation.AddStroke(deletedStrokes + scribbleStroke)))
        // Return the erased region in SCREEN coordinates (mirrors handleErase). The caller
        // pushes this rect to the SurfaceView/EPD via commitErase, and the surface bitmap
        // (windowedBitmap) is in screen space — returning page coords here pushed the wrong
        // region whenever scrolled/zoomed. The caller unions this with the scribble track so
        // the firmware ink is cleared in the same post.
        val effectedArea = page.toScreenCoordinates(inkBounds(deletedStrokes))
        page.drawAreaScreenCoordinates(screenArea = effectedArea)
        return effectedArea
    }
    return null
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

/** Erases in page coordinates and returns the affected screen area. */
fun handleErase(
    page: PageView, history: History, points: List<SimplePointF>, eraser: Eraser
): Rect? {
    val deletedStrokes = when (eraser) {
        Eraser.TRIM -> return handleTrim(page, history, points)
        Eraser.SELECT -> selectStrokesInLasso(page.strokes, points, LassoMode.TOUCH)
        Eraser.PEN -> selectStrokesFromPath(page.strokes, eraserSwath(points))
    }
    if (deletedStrokes.isEmpty()) return null
    val deletedStrokeIds = deletedStrokes.map { it.id }
    page.removeStrokes(deletedStrokeIds)

    history.addOperationsToHistory(page.currentPageId, listOf(Operation.AddStroke(deletedStrokes)))

    val effectedArea = page.toScreenCoordinates(inkBounds(deletedStrokes))
    page.drawAreaScreenCoordinates(screenArea = effectedArea)
    return effectedArea
}


// Removes only the ink inside the lasso; what is left of a stroke becomes new strokes.
private fun handleTrim(page: PageView, history: History, lasso: List<SimplePointF>): Rect? {
    if (lasso.size < 3) return null
    val trimmed = mutableListOf<Stroke>()
    val pieces = mutableListOf<Stroke>()
    val index = Lasso(lasso)

    for (stroke in page.strokes) {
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
    if (trimmed.isEmpty()) return null

    page.replaceStrokes(trimmed.map { it.id }, pieces)
    history.addOperationsToHistory(
        page.currentPageId, listOf(Operation.ReplaceStrokes(pieces.map { it.id }, trimmed))
    )

    val effectedArea = page.toScreenCoordinates(inkBounds(trimmed + pieces))
    page.drawAreaScreenCoordinates(screenArea = effectedArea)
    return effectedArea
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


// points is in page coordinates, returns effected area.
suspend fun cleanAllStrokes(
    page: PageView, history: History
): Rect? {
    val pageId = page.currentPageId
    return page.pageDataManager.withWholePage(pageId) {
        if (page.currentPageId != pageId) return@withWholePage null
        val deletedStrokes = page.strokes
        val deletedStrokeIds = deletedStrokes.map { it.id }
        if (deletedStrokes.isEmpty()) return@withWholePage null

        page.removeStrokes(deletedStrokeIds)
        history.addOperationsToHistory(pageId, listOf(Operation.AddStroke(deletedStrokes)))

        val effectedArea = page.toScreenCoordinates(inkBounds(deletedStrokes))
        page.drawAreaScreenCoordinates(screenArea = effectedArea)
        effectedArea
    }
}