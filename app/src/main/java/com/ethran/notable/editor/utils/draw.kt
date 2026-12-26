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
 * Adds a stroke through [touchPoints], in the coordinates of the page [page] shows, through [history],
 * which draws it: to that page, or in a notebook's strip to the page it lies on. Returns the screen area
 * of its ink, or null if drawing failed, which is logged here.
 */
fun handleDraw(
    page: PageView,
    history: History,
    strokeSize: Float,
    color: Int,
    pen: Pen,
    touchPoints: List<StrokePoint>
): Rect? {
    return try {
        // this is causing lagging and crushing, neo pens are not good
        history.commitDrawn(strokeThrough(page.currentPageId, touchPoints, strokeSize, color, pen))
    } catch (e: Exception) {
        log.e("Handle Draw: An error occurred while handling the drawing: ${e.message}")
        null
    }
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
        points = points.toStrokePoints(),
        color = color,
        // Pressure is normalized to [0,1] at capture (TouchPoint.toStrokePoint).
        maxPressure = MAX_PRESSURE_NORMALIZED
    )
}
