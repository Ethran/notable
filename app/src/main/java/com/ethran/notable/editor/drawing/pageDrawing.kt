package com.ethran.notable.editor.drawing

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.toRect
import androidx.core.graphics.withClip
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.utils.imageBounds
import com.ethran.notable.editor.utils.plus
import com.ethran.notable.utils.DomainError
import com.ethran.notable.utils.plus
import io.shipbook.shipbooksdk.ShipBook

private val pageDrawingLog = ShipBook.getLogger("PageDrawingLog")


/**
 * Draws [bitmap] where [image] lies on the page, moved by [offset]. A [bitmap] of null means that the image's
 * file couldn't be read. Returns what went wrong, after logging it, or null.
 */
fun drawImage(canvas: Canvas, image: Image, bitmap: Bitmap?, offset: Offset): DomainError? {
    if (bitmap == null) {
        pageDrawingLog.e("Could not get image ${image.id} from: ${image.uri}")
        return DomainError.NotFound("Image file at ${image.uri}")
    }
    return try {
        val rectOnCanvas = Rect(image.x, image.y, image.x + image.width, image.y + image.height) + offset
        canvas.drawBitmap(bitmap, null, rectOnCanvas, null)
        null
    } catch (e: Exception) {
        pageDrawingLog.e("Failed to render bitmap to canvas", e)
        DomainError.DrawingError("Canvas rendering failed: ${e.message}")
    }
}


fun drawDebugRectWithLabels(
    canvas: Canvas, rect: RectF, rectColor: Int = Color.RED, labelColor: Int = Color.BLUE
) {
    val rectPaint = Paint().apply {
        color = rectColor
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    pageDrawingLog.w("Drawing debug rect $rect")
    // Draw rectangle outline
    canvas.drawRect(rect, rectPaint)

    // Setup label paint
    val labelPaint = Paint().apply {
        color = labelColor
        textAlign = Paint.Align.LEFT
        textSize = 40f
        isAntiAlias = true
    }

    // Helper to format text
    fun format(x: Float, y: Float) = "(${x.toInt()}, ${y.toInt()})"

    val topLeftLabel = format(rect.left, rect.top)
    val topRightLabel = format(rect.right, rect.top)
    val bottomLeftLabel = format(rect.left, rect.bottom)
    val bottomRightLabel = format(rect.right, rect.bottom)

    val topRightTextWidth = labelPaint.measureText(topRightLabel)
    val bottomRightTextWidth = labelPaint.measureText(bottomRightLabel)

    // Draw coordinate labels at corners
    canvas.drawText(topLeftLabel, rect.left + 8f, rect.top + labelPaint.textSize, labelPaint)
    canvas.drawText(
        topRightLabel,
        rect.right - topRightTextWidth - 8f,
        rect.top + labelPaint.textSize,
        labelPaint
    )
    canvas.drawText(bottomLeftLabel, rect.left + 8f, rect.bottom - 8f, labelPaint)
    canvas.drawText(
        bottomRightLabel, rect.right - bottomRightTextWidth - 8f, rect.bottom - 8f, labelPaint
    )
}


/**
 * Draws the content of the page shown in [page] at [viewport] in [pageArea], within [canvasClipBounds] of the scaled
 * [canvas], over its background within [backgroundClipBounds] (none if null). Returns what went wrong, or null.
 */
fun drawOnCanvasFromPage(
    page: PageView,
    canvas: Canvas,
    viewport: PageViewport,
    canvasClipBounds: Rect,
    backgroundClipBounds: Rect?,
    pageArea: Rect,
): DomainError? {
    val shown = page.openPage
    val backgroundType = shown.backgroundType ?: BackgroundType.Native
    val background = shown.backgroundName
    pageDrawingLog.d("drawOnCanvasFromPage, zoom: ${viewport.zoom}, background: $background, type: $backgroundType")

    var error: DomainError? = null

    // Canvas is scaled, it will scale page area.
    canvas.withClip(canvasClipBounds) {
        backgroundClipBounds?.let {
            withClip(it) {
                drawColor(Color.WHITE)
                page.drawBgToCanvas(this, viewport)
            }
        }
        if (GlobalAppSettings.current.debugMode) {
            drawDebugRectWithLabels(canvas, RectF(canvasClipBounds), Color.BLACK)
        }
        error = try {
            page.contentPainter.draw(this, page.contentToDraw(shown.pageId).inArea(pageArea), viewport.scroll)
        } catch (e: Exception) {
            pageDrawingLog.e("Drawing the strokes and images of page ${shown.pageId} failed", e)
            DomainError.DrawingError("Strokes and images failed: ${e.message ?: e}")
        }
    }
    pageDrawingLog.d(
        "drawOnCanvasFromPage, finished drawing to canvas: ${canvas.hashCode()}"
    )
    return error
}

/** This content of a page, as far as it reaches into [area] of it. */
internal fun PageContent.inArea(area: Rect): PageContent = PageContent(
    strokes = strokes.filter { largestInkBounds(it).intersect(area) },
    images = images.filter { imageBounds(it).toRect().intersect(area) },
)

/**
 * Draws [content] into [canvas], which is scaled to page pixels and shows the page from [scroll] on. The images
 * come first, with their bitmaps from [bitmapOf], and the strokes over them, with [drawStrokes]. If an image fails,
 * the rest is drawn all the same. Returns what went wrong, after logging it, or null.
 */
@IgnorableReturnValue
fun drawContent(
    canvas: Canvas,
    content: PageContent,
    scroll: Offset,
    bitmapOf: (Image) -> Bitmap?,
    drawStrokes: (canvas: Canvas, strokes: List<Stroke>, offset: Offset) -> Unit,
): DomainError? {
    val errors = content.images.mapNotNull { drawImage(canvas, it, bitmapOf(it), -scroll) }
    drawStrokes(canvas, content.strokes, -scroll)
    return errors.reduceOrNull { all, error -> all + error }
}
