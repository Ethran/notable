package com.ethran.notable.editor

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.ui.graphics.toAndroidRect
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.core.graphics.toRect
import androidx.core.graphics.withClip
import androidx.core.graphics.withScale
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.editor.drawing.ContentPainter
import com.ethran.notable.editor.drawing.drawDebugRectWithLabels
import com.ethran.notable.editor.drawing.drawStrips
import com.ethran.notable.editor.drawing.largestInkBounds
import com.ethran.notable.editor.utils.imageBounds
import com.ethran.notable.editor.utils.minus
import com.ethran.notable.utils.DomainError
import io.shipbook.shipbooksdk.ShipBook

/**
 * What a draw of [page] at [viewport] goes by, in a view of [viewSize]. Taken on the main thread in one go, so that a
 * draw on another thread keeps to it when the view turns to another page meanwhile.
 */
internal class PageToDraw(
    val page: OpenPage,
    val viewport: PageViewport,
    val viewSize: IntSize,
    /** Whether the page's content shows on the strips around its sheet too. */
    val drawBesideSheet: Boolean,
    /** The ids of the ink an open selection has lifted off the page: the page is drawn without it. */
    val liftedIds: Set<String>,
)

/**
 * Draws a page as the editor shows it: its background, images and strokes, and the strips beside its sheet. Any thread
 * may draw.
 */
internal class PageRenderer(
    private val pageDataManager: PageDataManager,
    private val contentPainter: ContentPainter,
    private val pageBackground: PageBackground,
) {
    private val log = ShipBook.getLogger("PageRenderer")

    /**
     * Draws [screenArea] of [toDraw] into [canvas], which is scaled to its viewport's zoom. Returns what went wrong, or
     * null.
     */
    fun draw(canvas: Canvas, screenArea: Rect, toDraw: PageToDraw): DomainError? {
        val at = toDraw.viewport
        val (width, height) = toDraw.viewSize
        val area = sheetAreaFor(toDraw.page.sheet, at, width, height)
        if (area == IntRect(0, 0, width, height))
            return drawPageArea(canvas, screenArea, backgroundArea = screenArea, toDraw)

        val sheetRect = area.toAndroidRect()
        val onSheet = sheetRect.takeIf { it.intersect(screenArea) }
        canvas.withScale(1f / at.zoom, 1f / at.zoom) { drawStrips(this, screenArea, area, width, height) }
        val contentArea = if (toDraw.drawBesideSheet) screenArea else onSheet ?: return null
        return drawPageArea(canvas, contentArea, backgroundArea = onSheet, toDraw)
    }

    /** Draws [toDraw] in [screenArea], its background only in [backgroundArea] (none if null). */
    private fun drawPageArea(
        canvas: Canvas,
        screenArea: Rect,
        backgroundArea: Rect?,
        toDraw: PageToDraw,
    ): DomainError? {
        val at = toDraw.viewport
        val pageArea = at.toPage(screenArea)
        val canvasClipBounds = pageArea - at.scroll
        val backgroundClipBounds = backgroundArea?.let { at.toPage(it) - at.scroll }
        val shown = toDraw.page
        val backgroundType = shown.backgroundType ?: BackgroundType.Native
        val background = shown.backgroundName
        log.d("drawPageArea, zoom: ${at.zoom}, background: $background, type: $backgroundType")

        var error: DomainError? = null

        // Canvas is scaled, it will scale page area.
        canvas.withClip(canvasClipBounds) {
            backgroundClipBounds?.let {
                withClip(it) {
                    drawColor(Color.WHITE)
                    pageBackground.drawForEditor(this, shown, at)
                }
            }
            if (GlobalAppSettings.current.debugMode) {
                drawDebugRectWithLabels(canvas, RectF(canvasClipBounds), Color.BLACK)
            }
            error = try {
                contentPainter.draw(this, contentToDraw(toDraw, pageArea), at.scroll)
            } catch (e: Exception) {
                log.e("Drawing the strokes and images of page ${shown.pageId} failed", e)
                DomainError.DrawingError("Strokes and images failed: ${e.message ?: e}")
            }
        }
        log.d("drawPageArea, finished drawing to canvas: ${canvas.hashCode()}")
        return error
    }

    /** The content of [toDraw] in [area], without what an open selection has lifted off the page. */
    private fun contentToDraw(toDraw: PageToDraw, area: Rect): PageContent {
        val lifted = toDraw.liftedIds
        val content = pageDataManager.getContent(toDraw.page.pageId)
        return PageContent(
            strokes = content.strokes.filter { it.id !in lifted && largestInkBounds(it).intersect(area) },
            images = content.images.filter { it.id !in lifted && imageBounds(it).toRect().intersect(area) },
        )
    }
}
