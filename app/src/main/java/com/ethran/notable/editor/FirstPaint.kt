package com.ethran.notable.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.unit.IntRect
import androidx.core.graphics.withScale
import com.ethran.notable.R
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import com.ethran.notable.editor.drawing.drawBg
import com.ethran.notable.editor.drawing.drawStrips
import com.ethran.notable.editor.utils.decodeThumbnail
import com.ethran.notable.io.ThumbnailKey
import com.ethran.notable.io.ThumbnailQueueEntryPoint
import com.ethran.notable.io.thumbnailFile
import com.ethran.notable.io.thumbnailTop
import com.ethran.notable.screenShortSide
import dagger.hilt.EntryPoints
import io.shipbook.shipbooksdk.ShipBook

// Backgrounds are rendered this much larger than the current zoom so a small zoom-in reuses the
// cached bitmap instead of re-rendering.
private const val BACKGROUND_ZOOM_HEADROOM = 1.2f

/**
 * Draws a page before its strokes are loaded: its background and its thumbnail, so that drawing the
 * strokes over it changes few pixels. Also draws a page's background for the view.
 */
class FirstPaint(private val context: Context, private val pageDataManager: PageDataManager) {
    private val log = ShipBook.getLogger("FirstPaint")
    private val thumbnails by lazy {
        EntryPoints.get(context.applicationContext, ThumbnailQueueEntryPoint::class.java).thumbnailQueue()
    }

    /**
     * Draws [page] at [viewport] into an unscaled [canvas] the view's size: its background, its
     * current thumbnail over it, and the strips around its sheet. Without a current thumbnail, only
     * the background as far as it is ready: an outdated one would show what the page no longer has.
     */
    fun drawFirst(canvas: Canvas, page: OpenPage, viewport: PageViewport) {
        val key = thumbnailKey(page)
        val canUseThumbnail = canUseThumbnail(page, key)
        val start = System.currentTimeMillis()
        val thumbnail = if (canUseThumbnail && key != null) {
            thumbnailFile(context.cacheDir, page.pageId, key)?.takeIf { it.exists() }?.let { file ->
                val shown = thumbnails.shownThumbnail(page.pageId)?.takeIf { it.file == file }
                decodeThumbnail(file) { if (shown != null) thumbnails.repair(page.pageId, shown) }
            }
        } else null
        val from = when {
            thumbnail != null -> "its thumbnail, ${thumbnail.width} px wide"
            key == null -> "its background (no page record)"
            !canUseThumbnail -> "its background (the PDF changed since the thumbnail)"
            else -> "its background (no current thumbnail)"
        }
        canvas.drawColor(Color.WHITE)
        // The thumbnail includes the background, but on an infinite page it covers one screen
        // only. A native background is cheap, so it is drawn under it for the rest; a file one
        // only when there is no thumbnail. In page units, scaled by the canvas.
        if (page.backgroundType == BackgroundType.Native || thumbnail == null)
            canvas.withScale(viewport.zoom, viewport.zoom) { drawBackground(this, page, viewport, request = false) }
        thumbnail?.let { drawThumbnail(canvas, it, page.sheet, viewport, key?.top ?: 0) }
        val area = sheetAreaFor(page.sheet, viewport, canvas.width, canvas.height)
        if (area != IntRect(0, 0, canvas.width, canvas.height))
            drawStrips(canvas, Rect(0, 0, canvas.width, canvas.height), area, canvas.width, canvas.height)
        log.d("First paint of page ${page.pageId}: $from, in ${System.currentTimeMillis() - start} ms")
    }

    // The key of [page]'s current thumbnail; null without a page record.
    private fun thumbnailKey(page: OpenPage): ThumbnailKey? = page.record?.let {
        ThumbnailKey.of(it.updatedAt.time, page.backgroundFilePage, page.backgroundName, thumbnailTop(page.sheet, it.positionY))
    }

    // Whether [page]'s thumbnail of [key] shows its background file as it is now: a thumbnail
    // doesn't say which version of a PDF it was drawn with, only when it was written.
    private fun canUseThumbnail(page: OpenPage, key: ThumbnailKey?): Boolean {
        if (page.backgroundFilePage == null) return true
        val writtenAtMs = key?.let { thumbnailFile(context.cacheDir, page.pageId, it) }?.lastModified() ?: 0L
        return pageDataManager.canUseBackgroundPreview(page.backgroundName, writtenAtMs)
    }

    /**
     * Draws [thumbnail] where it lies on the page at [viewport], into an unscaled [canvas], and
     * recycles it. It shows the page from [top] down, as wide as the sheet, or on an infinite page
     * as the upright screen's short side.
     */
    private fun drawThumbnail(canvas: Canvas, thumbnail: Bitmap, sheet: SheetSize?, viewport: PageViewport, top: Int) {
        val pageWidth = (sheet?.width ?: screenShortSide).toFloat()
        val onPage = RectF(0f, top.toFloat(), pageWidth, top + pageWidth * thumbnail.height / thumbnail.width)
        canvas.withScale(viewport.zoom, viewport.zoom) {
            translate(-viewport.scroll.x, -viewport.scroll.y)
            drawBitmap(thumbnail, null, onPage, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        thumbnail.recycle()
    }

    /**
     * Draws the background of [page] at [viewport] into [canvas], scaled to the viewport's zoom.
     * With [request], a file background not ready in enough detail is rendered for a later draw;
     * without, only what is ready is drawn.
     */
    fun drawBackground(canvas: Canvas, page: OpenPage, viewport: PageViewport, request: Boolean = true) {
        drawBg(
            canvas = canvas,
            backgroundType = page.backgroundType ?: BackgroundType.Native,
            background = page.backgroundName,
            scroll = viewport.scroll,
            resourceBitmap = backgroundBitmap(page, viewport.zoom, request),
            scale = viewport.zoom,
            sheet = page.sheet,
            repeat = page.backgroundType is BackgroundType.ImageRepeating,
        )
    }

    // The background's bitmap: the built-in image, or the file's render as cached.
    private fun backgroundBitmap(page: OpenPage, scale: Float, request: Boolean): Bitmap? {
        val backgroundType = page.backgroundType ?: BackgroundType.Native
        val bg = page.backgroundName
        return when {
            backgroundType == BackgroundType.Native -> null
            backgroundType.isBuiltInImage(bg) ->
                ImageBitmap.imageResource(context.resources, R.drawable.iris).asAndroidBitmap()
            else -> page.backgroundFilePage?.let {
                if (request) getOrRequestBackground(page.pageId, bg, it, page.sheet, scale)
                else pageDataManager.readyBackground(bg, it)
            }
        }
    }

    /** Draws the best ready background and requests more detail on a worker when needed. */
    internal fun getOrRequestBackground(pageId: String, filePath: String, pageNumber: Int, sheet: SheetSize?, scale: Float): Bitmap? {
        val renderScale = (scale * BACKGROUND_ZOOM_HEADROOM).coerceAtLeast(scale + 0.1f)
        return pageDataManager.backgroundForDraw(
            pageId, filePath, pageNumber, backgroundRenderWidth(sheet, scale), backgroundRenderWidth(sheet, renderScale)
        )
    }
}
