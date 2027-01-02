package com.ethran.notable.editor.notebook

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import androidx.compose.ui.graphics.toAndroidRect
import androidx.core.graphics.withClip
import androidx.core.graphics.withScale
import com.ethran.notable.data.PageContent
import com.ethran.notable.editor.OpenPage
import com.ethran.notable.editor.PageViewport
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
 * Draws a [NotebookStrip] as a [StripViewport] shows it: the desk, then every page's paper, then every
 * page's ink, so that ink running over the edge of its page can show on the page next to it
 * ([StripViewport.contentArea]). A page with a preview is drawn as that, both at once, and one that isn't ready
 * and has none as its paper alone.
 *
 * Everything moves with the pages, the desk's dots too. So after a scroll only the part of the
 * screen it exposed needs drawing, and that part comes out as in a drawing of the whole screen.
 *
 * @param getContent a page's strokes and images, those of them to be drawn.
 * @param contentPainter draws that. Images it has not read yet are left out.
 * @param paper draws a page's background, in page units.
 * @param previewOf what stands in for a page, or null.
 * @param isReady whether a page's ink can be drawn.
 */
internal class StripRenderer(
    private val getContent: (pageId: String) -> PageContent,
    private val contentPainter: ContentPainter,
    private val paper: (canvas: Canvas, page: OpenPage, viewport: PageViewport) -> Unit,
    private val previewOf: (pageId: String) -> Bitmap?,
    private val isReady: (pageId: String) -> Boolean,
) {
    private val log = ShipBook.getLogger("StripRenderer")
    private val previewPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    /**
     * Draws [area] of the screen into [canvas], which is scaled by the view's zoom. Returns what went wrong,
     * or null.
     */
    fun draw(canvas: Canvas, strip: NotebookStrip, view: StripViewport, area: Rect): DomainError? {
        val zoom = view.viewport.zoom
        val start = System.nanoTime()
        var error: DomainError? = null
        val previewed = HashSet<String>()
        // In screen pixels, as the pages' places on the screen are.
        canvas.withScale(1f / zoom, 1f / zoom) {
            withClip(area) {
                drawDesk(this, area, view.origin)
                // A page's edge is drawn just outside its sheet.
                for (page in view.pagesBetween(area.top - SHEET_EDGE, area.bottom + SHEET_EDGE)) {
                    val sheet = view.screenAreaOf(page).toAndroidRect()
                    val preview = previewOf(page.pageId)
                    if (preview != null) {
                        drawBitmap(preview, null, sheet, previewPaint)
                        previewed += page.pageId
                    } else withClip(sheet) {
                        drawColor(Color.WHITE)
                        withScale(zoom, zoom) { paper(this, strip.page(page.pageId), view.viewportOf(page)) }
                    }
                    drawSheetEdge(this, sheet)
                }
                val room = contentPainter.newRoom()
                for (page in view.pagesWithContentBetween(area.top, area.bottom)) {
                    if (page.pageId in previewed || !isReady(page.pageId)) continue
                    val shown = view.contentArea(page).toAndroidRect()
                    if (!shown.intersect(area)) continue
                    drawPageContent(this, getContent(page.pageId), view.viewportOf(page), shown, room)
                        ?.let { new -> error = error?.let { it + new } ?: new }
                }
            }
        }
        log.d("Drew $area in ${(System.nanoTime() - start) / 1_000_000} ms")
        return error
    }

    /** Draws the [content] of a page at [viewport] into the part [shown] of the screen. */
    private fun drawPageContent(
        canvas: Canvas, content: PageContent, viewport: PageViewport, shown: Rect, room: StrokeRecorder.Room,
    ): DomainError? {
        val [scroll, zoom] = viewport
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
                    contentPainter.draw(this, content.inArea(onPage), scroll, room)
                } catch (e: Exception) {
                    log.e("Drawing the ink of a page failed", e)
                    DomainError.DrawingError("Strokes failed: ${e.message ?: e.toString()}")
                }
            }
        }
        return error
    }
}
