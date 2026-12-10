package com.ethran.notable.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.ui.unit.IntRect
import androidx.core.graphics.withScale
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.drawing.drawStrips
import com.ethran.notable.editor.utils.decodeThumbnail
import com.ethran.notable.io.ThumbnailKey
import com.ethran.notable.io.ThumbnailQueue
import com.ethran.notable.io.ThumbnailQueueEntryPoint
import com.ethran.notable.io.matchesThumbnailBackground
import com.ethran.notable.io.thumbnailFile
import com.ethran.notable.io.thumbnailTop
import com.ethran.notable.screenShortSide
import dagger.hilt.EntryPoints
import io.shipbook.shipbooksdk.ShipBook

/** Paints the editor viewport while the page content loads. */
internal class FirstPaint(
    private val context: Context,
    private val pageDataManager: PageDataManager,
    private val pageBackground: PageBackground = PageBackground(context, pageDataManager),
    thumbnailQueue: () -> ThumbnailQueue = {
        EntryPoints.get(context.applicationContext, ThumbnailQueueEntryPoint::class.java).thumbnailQueue()
    },
) {
    private val log = ShipBook.getLogger("FirstPaint")
    private val thumbnails by lazy(thumbnailQueue)

    /**
     * Draws [page] at [viewport] into an unscaled [canvas] the view's size: its background, its
     * current thumbnail over it, and the strips around its sheet. Without a current thumbnail, only
     * the background as far as it is ready: an outdated one would show what the page no longer has.
     */
    fun drawFirst(canvas: Canvas, page: OpenPage, viewport: PageViewport) {
        val start = System.currentTimeMillis()
        val key = thumbnailKey(page)
        val file = key?.let { thumbnailFile(context.cacheDir, page.pageId, it) }?.takeIf { it.exists() }
        val revision = page.backgroundFilePage?.let { pageDataManager.thumbnailBackgroundRevision(page.backgroundName) }
        val shown = file?.let { thumbnails.shownThumbnail(page.pageId)?.takeIf { shown -> shown.file == file } }
        val canUseThumbnail = file != null && matchesThumbnailBackground(revision, shown?.backgroundRevision)
        val thumbnail = file?.takeIf { canUseThumbnail }?.let {
            decodeThumbnail(it) { thumbnails.repair(page.pageId, it, shown, fullWidth = true) }
        }
        val from = when {
            thumbnail != null -> "its thumbnail, ${thumbnail.width} px wide"
            key == null -> "its background (no page record)"
            file != null && !canUseThumbnail -> "its background (the file changed since the thumbnail)"
            else -> "its background (no current thumbnail)"
        }
        canvas.drawColor(Color.WHITE)
        // The thumbnail includes the background, but on an infinite page it covers one screen
        // only. A native background is cheap, so it is drawn under it for the rest; a file one
        // only when there is no thumbnail. In page units, scaled by the canvas.
        if (thumbnail == null || (page.sheet == null && page.backgroundType == BackgroundType.Native))
            canvas.withScale(viewport.zoom, viewport.zoom) { pageBackground.drawReady(this, page, viewport) }
        thumbnail?.let { drawThumbnail(canvas, it, page.sheet, viewport, key.top) }
        val area = sheetAreaFor(page.sheet, viewport, canvas.width, canvas.height)
        if (area != IntRect(0, 0, canvas.width, canvas.height))
            drawStrips(canvas, Rect(0, 0, canvas.width, canvas.height), area, canvas.width, canvas.height)
        log.d("First paint of page ${page.pageId}: $from, in ${System.currentTimeMillis() - start} ms")
    }

    // The key of [page]'s current thumbnail; null without a page record.
    private fun thumbnailKey(page: OpenPage): ThumbnailKey? = page.record?.let {
        ThumbnailKey.of(it.updatedAt.time, page.backgroundFilePage, page.backgroundName, thumbnailTop(page.sheet, it.positionY))
    }

    /**
     * Draws [thumbnail] where it lies on the page at [viewport], into an unscaled [canvas], and
     * recycles it. It shows the page from [top] down, as wide as the sheet, or on an infinite page
     * as the upright screen's short side.
     */
    private fun drawThumbnail(canvas: Canvas, thumbnail: Bitmap, sheet: SheetSize?, viewport: PageViewport, top: Int) {
        val pageWidth = (sheet?.width ?: screenShortSide).toFloat()
        val height = sheet?.height?.toFloat() ?: pageWidth * thumbnail.height / thumbnail.width
        val onPage = RectF(0f, top.toFloat(), pageWidth, top + height)
        canvas.withScale(viewport.zoom, viewport.zoom) {
            translate(-viewport.scroll.x, -viewport.scroll.y)
            drawBitmap(thumbnail, null, onPage, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        thumbnail.recycle()
    }
}
