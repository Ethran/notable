package com.ethran.notable.editor.utils

import com.ethran.notable.data.db.MAX_PRESSURE_NORMALIZED
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.state.History
import io.shipbook.shipbooksdk.ShipBook


private val log = ShipBook.getLogger("draw")

/**
 * Adds a stroke through [touchPoints], in the coordinates of page [pageId], through [history], which
 * draws it: to that page, or in a notebook's strip to the page it lies on. Returns false if another page
 * is shown by now, which adds nothing, or if drawing failed. Both cases are logged here.
 */
@IgnorableReturnValue
fun handleDraw(
    page: PageView,
    pageId: String,
    history: History,
    strokeSize: Float,
    color: Int,
    pen: Pen,
    touchPoints: List<StrokePoint>
): Boolean {
    if (pageId != page.currentPageId) {
        log.i("Handle Draw: page $pageId is no longer shown, stroke dropped")
        return false
    }
    try {
        // this is causing lagging and crushing, neo pens are not good
        history.commitDrawn(strokeThrough(pageId, touchPoints, strokeSize, color, pen))
    } catch (e: Exception) {
        log.e("Handle Draw: An error occurred while handling the drawing: ${e.message}")
        return false
    }
    return true
}

/** The stroke [pen] draws through [points], in the coordinates of page [pageId]. */
fun strokeThrough(pageId: String, points: List<StrokePoint>, strokeSize: Float, color: Int, pen: Pen): Stroke {
    val boundingBox = calculateBoundingBox(points) { Pair(it.x, it.y) }

    //move rectangle
    boundingBox.inset(-strokeSize, -strokeSize)

    return Stroke(
        size = strokeSize,
        pen = pen,
        pageId = pageId,
        top = boundingBox.top,
        bottom = boundingBox.bottom,
        left = boundingBox.left,
        right = boundingBox.right,
        points = points,
        color = color,
        // Pressure is normalized to [0,1] at capture (TouchPoint.toStrokePoint).
        maxPressure = MAX_PRESSURE_NORMALIZED
    )
}
