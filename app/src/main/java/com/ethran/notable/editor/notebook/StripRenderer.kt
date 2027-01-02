package com.ethran.notable.editor.notebook

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import androidx.compose.ui.graphics.toAndroidRect
import androidx.core.graphics.withClip
import androidx.core.graphics.withScale
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.editor.DrawnPage
import com.ethran.notable.editor.PageBackground
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.drawing.ContentPainter
import com.ethran.notable.editor.drawing.SHEET_EDGE
import com.ethran.notable.editor.drawing.drawDesk
import com.ethran.notable.editor.drawing.drawSheetEdge
import com.ethran.notable.editor.drawing.inArea
import com.ethran.notable.utils.DomainError
import com.ethran.notable.utils.plus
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
    private val previewPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    /**
     * Draws [screenArea] of [strip] without the ink in [liftedIds] into [canvas], which is scaled by the view's zoom.
     * Returns what went wrong, or null.
     */
    fun draw(canvas: Canvas, screenArea: Rect, strip: StripToDraw, liftedIds: Set<String>): DomainError? {
        val zoom = strip.view.viewport.zoom
        var error: DomainError? = null
        // In screen pixels, as the pages' places on the screen are.
        canvas.withScale(1f / zoom, 1f / zoom) {
            withClip(screenArea) {
                drawDesk(this, screenArea, strip.view.origin)
                drawPaper(this, screenArea, strip)
                error = drawInk(this, strip.loadedPages.mapNotNull { inkOf(it, strip.view, screenArea, liftedIds) })
            }
        }
        return error
    }

    private fun drawPaper(canvas: Canvas, screenArea: Rect, strip: StripToDraw) {
        val view = strip.view
        // A page's edge is drawn just outside its sheet.
        for (placed in view.visiblePages(screenArea.top - SHEET_EDGE, screenArea.bottom + SHEET_EDGE)) {
            val sheet = view.screenAreaOf(placed).toAndroidRect()
            // Drawing a background asks for it, so not for the edge alone.
            if (Rect.intersects(sheet, screenArea)) drawSheet(canvas, sheet, placed, strip)
            drawSheetEdge(canvas, sheet)
        }
    }

    /** Draws the paper of [placed], which lies at [sheet] on the screen, or its preview. */
    private fun drawSheet(canvas: Canvas, sheet: Rect, placed: PlacedPage, strip: StripToDraw) {
        val preview = strip.previewOf(placed.pageId)
        if (preview != null) return canvas.drawBitmap(preview, null, sheet, previewPaint)
        val page = strip.page(placed.pageId)
        val viewport = strip.view.viewportOf(placed)
        canvas.withClip(sheet) {
            drawColor(Color.WHITE)
            withScale(viewport.zoom, viewport.zoom) {
                if (strip.isLoaded(placed.pageId)) pageBackground.drawForEditor(this, page, viewport)
                else pageBackground.drawWithoutFile(this, page, viewport)
            }
        }
    }

    /** The [content] of a page at [viewport], to be drawn in [area] of the screen. */
    private class PageInk(val content: PageContent, val viewport: PageViewport, val area: Rect)

    /** What [drawn] shows in [screenArea] without the [liftedIds], or null if it isn't there. */
    private fun inkOf(drawn: DrawnPage, view: StripViewport, screenArea: Rect, liftedIds: Set<String>): PageInk? {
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
        return PageInk(pageDataManager.getContent(pageId).inArea(onPage).without(liftedIds), drawn.viewport, shown)
    }

    /** A page that fails doesn't keep the others from being drawn. */
    private fun drawInk(canvas: Canvas, pages: List<PageInk>): DomainError? {
        contentPainter.recordMissing(pages.flatMap { it.content.strokes })
        var error: DomainError? = null
        for (page in pages) canvas.withClip(page.area) {
            val [scroll, zoom] = page.viewport
            withScale(zoom, zoom) {
                contentPainter.draw(this, page.content, scroll)?.let { new -> error = error?.plus(new) ?: new }
            }
        }
        return error
    }
}
