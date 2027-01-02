package com.ethran.notable.editor

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.ui.graphics.toAndroidRect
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
import kotlinx.coroutines.flow.StateFlow

/**
 * Draws the page a view shows: its background, images and strokes, and the strips beside its sheet. Any thread may draw,
 * at any viewport: nothing here changes with a draw.
 *
 * @param openPage the page shown.
 * @param liftedIds the ids of the ink an open selection has lifted off the page: the page is drawn without it.
 */
internal class PageRenderer(
    private val openPage: StateFlow<OpenPage>,
    private val viewportController: ViewportController,
    private val pageDataManager: PageDataManager,
    private val contentPainter: ContentPainter,
    private val pageBackground: PageBackground,
    private val liftedIds: () -> Set<String>,
) {
    private val log = ShipBook.getLogger("PageRenderer")

    /**
     * Draws [screenArea] of the page at viewport [at] into [canvas], which is scaled to its zoom. Returns what went
     * wrong, or null.
     */
    fun draw(canvas: Canvas, screenArea: Rect, at: PageViewport): DomainError? {
        val size = viewportController.size
        val area = viewportController.sheetArea(at)
        if (viewportController.fillsView(area))
            return drawPageArea(canvas, screenArea, backgroundArea = screenArea, at)

        val sheetRect = area.toAndroidRect()
        val onSheet = sheetRect.takeIf { it.intersect(screenArea) }
        canvas.withScale(1f / at.zoom, 1f / at.zoom) { drawStrips(this, screenArea, area, size.width, size.height) }
        val contentArea = if (viewportController.writeBesideSheet) screenArea else onSheet ?: return null
        return drawPageArea(canvas, contentArea, backgroundArea = onSheet, at)
    }

    /** Draws the page at viewport [at] in [screenArea], its background only in [backgroundArea] (none if null). */
    private fun drawPageArea(
        canvas: Canvas,
        screenArea: Rect,
        backgroundArea: Rect?,
        at: PageViewport,
    ): DomainError? {
        val pageArea = at.toPage(screenArea)
        val canvasClipBounds = pageArea - at.scroll
        val backgroundClipBounds = backgroundArea?.let { at.toPage(it) - at.scroll }
        val shown = openPage.value
        val backgroundType = shown.backgroundType ?: BackgroundType.Native
        val background = shown.backgroundName
        log.d("drawPageArea, zoom: ${at.zoom}, background: $background, type: $backgroundType")

        var error: DomainError? = null

        // Canvas is scaled, it will scale page area.
        canvas.withClip(canvasClipBounds) {
            backgroundClipBounds?.let {
                withClip(it) {
                    drawColor(Color.WHITE)
                    drawBackground(this, at)
                }
            }
            if (GlobalAppSettings.current.debugMode) {
                drawDebugRectWithLabels(canvas, RectF(canvasClipBounds), Color.BLACK)
            }
            error = try {
                contentPainter.draw(this, contentToDraw(pageArea), at.scroll)
            } catch (e: Exception) {
                log.e("Drawing the strokes and images of page ${shown.pageId} failed", e)
                DomainError.DrawingError("Strokes and images failed: ${e.message ?: e}")
            }
        }
        log.d("drawPageArea, finished drawing to canvas: ${canvas.hashCode()}")
        return error
    }

    fun drawBackground(canvas: Canvas, at: PageViewport) = pageBackground.drawForEditor(canvas, openPage.value, at)

    /** The shown page's content in [area], without what an open selection has lifted off the page. */
    private fun contentToDraw(area: Rect): PageContent {
        val lifted = liftedIds()
        val content = pageDataManager.getContent(openPage.value.pageId)
        return PageContent(
            strokes = content.strokes.filter { it.id !in lifted && largestInkBounds(it).intersect(area) },
            images = content.images.filter { it.id !in lifted && imageBounds(it).toRect().intersect(area) },
        )
    }
}
