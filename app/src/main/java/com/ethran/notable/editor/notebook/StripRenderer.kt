package com.ethran.notable.editor.notebook

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import androidx.compose.ui.graphics.toAndroidRect
import androidx.core.graphics.withClip
import androidx.core.graphics.withScale
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.editor.DrawnPage
import com.ethran.notable.editor.PageBackground
import com.ethran.notable.editor.drawing.ContentPainter
import com.ethran.notable.editor.drawing.SHEET_EDGE
import com.ethran.notable.editor.drawing.StrokeRecorder
import com.ethran.notable.editor.drawing.drawDesk
import com.ethran.notable.editor.drawing.drawSheetEdge
import com.ethran.notable.editor.drawing.inArea
import com.ethran.notable.utils.DomainError
import com.ethran.notable.utils.plus
import io.shipbook.shipbooksdk.ShipBook
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Draws a notebook's strip: the desk, then every page's paper, then every page's ink, so that ink running over the edge
 * of its page shows on the page next to it ([StripViewport.inkArea]). A page that
 * isn't loaded is drawn as its preview, or else as its paper only.
 *
 * Everything moves with the pages, the desk's dots too. So after a scroll only the part of the screen it exposed needs
 * drawing, and that comes out as in a drawing of the whole screen. Any thread may draw.
 */
internal class StripRenderer(
    private val pageDataManager: PageDataManager,
    private val contentPainter: ContentPainter,
    private val pageBackground: PageBackground,
) {
    private val log = ShipBook.getLogger("StripRenderer")
    private val previewPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    /** Draws [screenArea] of [strip] into [canvas], which is scaled by the view's zoom. Returns what went wrong, or null. */
    fun draw(canvas: Canvas, screenArea: Rect, strip: StripToDraw): DomainError? {
        val zoom = strip.view.viewport.zoom
        var error: DomainError? = null
        // In screen pixels, as the pages' places on the screen are.
        canvas.withScale(1f / zoom, 1f / zoom) {
            withClip(screenArea) {
                drawDesk(this, screenArea, strip.view.origin)
                drawPaper(this, screenArea, strip)
                val budget = contentPainter.newRecordingBudget()
                for (drawn in strip.loadedPages)
                    drawInk(this, screenArea, strip.view, drawn, budget)?.let { new -> error = error?.plus(new) ?: new }
            }
        }
        return error
    }

    private fun drawPaper(canvas: Canvas, screenArea: Rect, strip: StripToDraw) {
        val view = strip.view
        val zoom = view.viewport.zoom
        // A page's edge is drawn just outside its sheet.
        for (placed in view.visiblePages(screenArea.top - SHEET_EDGE, screenArea.bottom + SHEET_EDGE)) {
            val sheet = view.screenAreaOf(placed).toAndroidRect()
            val page = strip.page(placed.pageId)
            val preview = strip.previewOf(placed.pageId)
            if (preview != null) canvas.drawBitmap(preview, null, sheet, previewPaint)
            else canvas.withClip(sheet) {
                drawColor(Color.WHITE)
                withScale(zoom, zoom) {
                    if (strip.isLoaded(placed.pageId)) pageBackground.drawForEditor(this, page, view.viewportOf(placed))
                    else pageBackground.drawWithoutFile(this, page, view.viewportOf(placed))
                }
            }
            drawSheetEdge(canvas, sheet)
        }
    }

    private fun drawInk(
        canvas: Canvas, screenArea: Rect, view: StripViewport, drawn: DrawnPage, budget: StrokeRecorder.RecordingBudget,
    ): DomainError? {
        val pageId = drawn.page.pageId
        val shown = view.inkArea(checkNotNull(view.layout[pageId])).toAndroidRect()
        if (!shown.intersect(screenArea)) return null
        val [scroll, zoom] = drawn.viewport
        val onPage = Rect(
            floor(shown.left / zoom + scroll.x).toInt(),
            floor(shown.top / zoom + scroll.y).toInt(),
            ceil(shown.right / zoom + scroll.x).toInt(),
            ceil(shown.bottom / zoom + scroll.y).toInt(),
        )
        var error: DomainError? = null
        canvas.withClip(shown) {
            withScale(zoom, zoom) {
                error = try {
                    contentPainter.draw(this, pageDataManager.getContent(pageId).inArea(onPage), scroll, budget)
                } catch (e: Exception) {
                    log.e("Drawing the strokes and images of page $pageId failed", e)
                    DomainError.DrawingError("Strokes and images failed: ${e.message ?: e}")
                }
            }
        }
        return error
    }
}
