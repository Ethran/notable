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
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.utils.imageBounds
import com.ethran.notable.editor.utils.plus
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.DomainError
import com.ethran.notable.utils.onError
import com.ethran.notable.utils.plus
import io.shipbook.shipbooksdk.ShipBook

private val pageDrawingLog = ShipBook.getLogger("PageDrawingLog")


/**
 * Draws [bitmap] where [image] lies on the page, moved by [offset]. Without a [bitmap] it returns an
 * error: the image's file couldn't be read. Failures are logged here, so the result may be ignored.
 */
@IgnorableReturnValue
fun drawImage(canvas: Canvas, image: Image, bitmap: Bitmap?, offset: Offset): AppResult<Unit, DomainError> {
    if (bitmap == null) {
        pageDrawingLog.e("Could not get image ${image.id} from: ${image.uri}")
        return AppResult.Error(DomainError.NotFound("Image file at ${image.uri}"))
    }
    return try {
        val rectOnCanvas = Rect(image.x, image.y, image.x + image.width, image.y + image.height) + offset
        canvas.drawBitmap(bitmap, null, rectOnCanvas, null)
        AppResult.Success(Unit)
    } catch (e: Exception) {
        pageDrawingLog.e("Failed to render bitmap to canvas", e)
        AppResult.Error(DomainError.DrawingError("Canvas rendering failed: ${e.message}"))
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
 * Draws [page]'s content in [pageArea], within [canvasClipBounds] of the scaled [canvas], over its
 * background within [backgroundClipBounds] (none if null). Ink with an id in [liftedIds] is left out.
 */
fun drawOnCanvasFromPage(
    page: PageView,
    canvas: Canvas,
    canvasClipBounds: Rect,
    backgroundClipBounds: Rect?,
    pageArea: Rect,
    liftedIds: Set<String> = emptySet(),
): AppResult<Unit, DomainError> {
    val zoomLevel = page.zoom
    val shown = page.openPage
    val backgroundType = shown.backgroundType ?: BackgroundType.Native
    val background = shown.backgroundName
    pageDrawingLog.d("drawOnCanvasFromPage, zoom: $zoomLevel, background: $background, type: $backgroundType")

    var persistentError: DomainError? = null

    // Canvas is scaled, it will scale page area.
    canvas.withClip(canvasClipBounds) {
        backgroundClipBounds?.let {
            withClip(it) {
                drawColor(Color.WHITE)
                page.drawBgToCanvas(this)
            }
        }
        if (GlobalAppSettings.current.debugMode) {
            drawDebugRectWithLabels(canvas, RectF(canvasClipBounds), Color.BLACK)
        }
        try {
            page.images.forEach { image ->
                if (image.id in liftedIds) return@forEach
                pageDrawingLog.i("PageView.kt: drawing image!")
                val bounds = imageBounds(image)
                // if stroke is not inside page section
                if (!bounds.toRect().intersect(pageArea)) return@forEach
                // Left out until it is read: the page is drawn again then.
                if (page.imageCache.isPending(image)) return@forEach
                drawImage(this, image, page.imageCache.bitmapOf(image), -page.scroll).onError { error ->
                    pageDrawingLog.e("Individual image failed: ${error.userMessage}")
                    persistentError = persistentError?.let { it + error } ?: error
                }
            }
        } catch (e: Exception) {
            pageDrawingLog.e("PageView.kt(${page.currentPageId}): Images failed", e)
            val error = if (e.message?.contains("permission") == true) {
                DomainError.DrawingError("Permission denied: Unable to access image.")
            } else {
                DomainError.DrawingError("Failed to load images.")
            }
            persistentError = persistentError?.let { it + error } ?: error
        }
        try {
            val strokesInArea = page.strokes.filter { stroke ->
                stroke.id !in liftedIds && largestInkBounds(stroke).intersect(pageArea)
            }
            page.strokeRecorder.drawStrokes(this, strokesInArea, -page.scroll)
        } catch (e: Exception) {
            val error = DomainError.DrawingError("Strokes failed: ${e.message ?: e.toString()}")
            pageDrawingLog.e("PageView.kt: ${error.userMessage}", e)
            persistentError = persistentError?.let { it + error } ?: error
        }
    }
    pageDrawingLog.d(
        "drawOnCanvasFromPage, finished drawing to canvas: ${canvas.hashCode()}"
    )
    return persistentError?.let { AppResult.Error(it) } ?: AppResult.Success(Unit)
}