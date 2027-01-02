package com.ethran.notable.editor.utils

import android.graphics.Rect
import com.ethran.notable.data.db.MAX_PRESSURE_NORMALIZED
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.toStrokePoints
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.state.History
import io.shipbook.shipbooksdk.ShipBook


private val log = ShipBook.getLogger("draw")

/**
 * Adds a stroke through [touchPoints] to [pageId], the page the pen went down on, through [history],
 * which draws it.
 * [touchPoints] are in that page's coordinates; in a strip the stroke goes to the page it begins on.
 * Returns the screen area of its ink, or null if [pageId] isn't shown any more, which adds nothing, or
 * if drawing failed. Both cases are logged here.
 */
fun handleDraw(
    page: PageView,
    pageId: String,
    history: History,
    strokeSize: Float,
    color: Int,
    pen: Pen,
    touchPoints: List<StrokePoint>
): Rect? {
    if (!page.shows(pageId)) {
        log.i("Handle Draw: page $pageId is no longer shown, stroke dropped")
        return null
    }
    return try {
        // this is causing lagging and crushing, neo pens are not good
        history.commitStroke(createStroke(pageId, touchPoints, strokeSize, color, pen))
    } catch (e: Exception) {
        log.e("Handle Draw: An error occurred while handling the drawing: ${e.message}")
        null
    }
}

/** The stroke [pen] draws on page [pageId] through [points], which are in its coordinates. */
fun createStroke(pageId: String, points: List<StrokePoint>, strokeSize: Float, color: Int, pen: Pen): Stroke {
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
        points = points.toStrokePoints(),
        color = color,
        // Pressure is normalized to [0,1] at capture (TouchPoint.toStrokePoint).
        maxPressure = MAX_PRESSURE_NORMALIZED
    )
}
