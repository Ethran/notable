package com.ethran.notable.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.ui.unit.IntRect
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withScale
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import com.ethran.notable.editor.drawing.drawStrips
import com.ethran.notable.editor.utils.decodeThumbnail
import com.ethran.notable.io.Thumbnail
import com.ethran.notable.io.ThumbnailKey
import com.ethran.notable.io.ThumbnailQueue
import com.ethran.notable.io.ThumbnailQueueEntryPoint
import com.ethran.notable.io.matchesThumbnailBackground
import com.ethran.notable.io.thumbnailFile
import com.ethran.notable.io.thumbnailTop
import com.ethran.notable.screenShortSide
import com.ethran.notable.utils.ensureNotMainThread
import dagger.hilt.EntryPoints
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import java.io.File

/**
 * Paints the editor viewport while the page content loads, and gives the bitmap a page opens with,
 * for a QuickNav preview. For a notebook's strip it reads its pages' [preview]s.
 */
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
     * The bitmap [page] opens with at [viewport] in a view [width] x [height]: a copy of its bitmap
     * on [PageDataManager]'s shelf, left there for the page to open with, or else a new bitmap drawn
     * by [drawFirst]. A PDF background changed since the thumbnail is rendered first if it is not
     * ready: the thumbnail can't stand in for it, and the page then opens with it ready too.
     */
    suspend fun firstBitmap(page: OpenPage, viewport: PageViewport, width: Int, height: Int, edited: Boolean): Bitmap {
        ensureNotMainThread("FirstPaint.firstBitmap")
        // The same checks as opening the page: a received PDF changed by another app first.
        if (page.backgroundFilePage != null) pageDataManager.revalidateReceivedBackground(page.pageId)
        // Taken off the shelf while it is copied, so no view draws into it meanwhile (a view
        // opening the page then draws its own), and put back after.
        pageDataManager.takeBitmapToShow(page.pageId, viewport, page.backgroundStyle, page.backgroundSource)?.let { shelved ->
            val copy = try {
                // Null if there is no memory for it: then it is drawn below.
                shelved.bitmap.takeIf { it.width == width && it.height == height }
                    ?.let { it.copy(it.config ?: Bitmap.Config.ARGB_8888, false) }
            } finally {
                pageDataManager.putBack(page.pageId, shelved)
            } ?: return@let
            if (pageDataManager.isCurrentFrame(page.pageId, shelved.background, page.backgroundStyle)) {
                log.d("First bitmap of page ${page.pageId}: a copy of its bitmap on the shelf")
                return copy
            }
            copy.recycle()
        }
        val choice = thumbnailChoice(page, edited)
        val filePage = page.backgroundFilePage
        if (filePage != null && !choice.backgroundMatches && pageDataManager.readyBackground(page.backgroundName, filePage) == null) {
            val renderWidth = backgroundRenderWidth(page.sheet, viewport.zoom)
            pageDataManager.warmBackground(page.backgroundName, filePage, renderWidth)
        }
        return createBitmap(width, height).also { drawFirst(Canvas(it), page, viewport, choice) }
    }

    /**
     * Draws the opening viewport from the ready background and the current thumbnail. [applyEdit] is
     * whether the page had unsaved edits when its record was read: then the record, and so its
     * thumbnail, may show ink the page no longer has.
     */
    fun drawFirst(canvas: Canvas, page: OpenPage, viewport: PageViewport, edited: Boolean) =
        drawFirst(canvas, page, viewport, thumbnailChoice(page, edited))

    private fun drawFirst(canvas: Canvas, page: OpenPage, viewport: PageViewport, choice: ThumbnailChoice) {
        val start = System.currentTimeMillis()
        val [key, file, shown] = choice
        val canUseThumbnail = choice.usable
        val thumbnail = file?.takeIf { canUseThumbnail }?.let {
            decodeThumbnail(it) { thumbnails.repair(page.pageId, it, shown, fullWidth = true) }
        }
        val from = when {
            thumbnail != null -> "its thumbnail, ${thumbnail.width} px wide"
            key == null -> "its background (no page record)"
            file != null && choice.edited -> "its background (unsaved edits)"
            file != null && !canUseThumbnail -> "its background (the file changed since the thumbnail)"
            else -> "its background (no current thumbnail)"
        }
        canvas.drawColor(Color.WHITE)
        // The thumbnail includes the background, but on an infinite page it covers one screen
        // only, so the ready background is drawn under it for the rest. In page units.
        if (thumbnail == null || page.sheet == null)
            canvas.withScale(viewport.zoom, viewport.zoom) { pageBackground.drawReady(this, page, viewport) }
        thumbnail?.let { drawThumbnail(canvas, it, page.sheet, viewport, key?.top ?: 0) }
        val area = areaOnView(page.sheet?.area, viewport, canvas.width, canvas.height)
        if (area != IntRect(0, 0, canvas.width, canvas.height))
            drawStrips(canvas, Rect(0, 0, canvas.width, canvas.height), area, canvas.width, canvas.height)
        log.d("First paint of page ${page.pageId}: $from, in ${System.currentTimeMillis() - start} ms")
    }

    /**
     * [page]'s thumbnail, at least [width] pixels wide if it is stored so, or null if it has none that
     * shows the page as it is now. With [wait] the page isn't about to be loaded: its thumbnail is then
     * asked for, and waited for.
     */
    suspend fun preview(page: OpenPage, width: Int, wait: Boolean): Bitmap? {
        val preview = currentPreview(page, width)
        if (preview != null || !wait) return preview
        return thumbnails.thumbnail(page.pageId).mapNotNull { currentPreview(page, width) }.first()
    }

    private suspend fun currentPreview(page: OpenPage, width: Int): Bitmap? {
        // Checked before the record is read: a page clean by then has its edits in the record. Only its
        // content: a page with a sheet has the same thumbnail wherever it was left.
        val edited = pageDataManager.hasUnsavedContent(page.pageId)
        val record = pageDataManager.getPageRecord(page.pageId) ?: return null
        val choice = thumbnailChoice(page.copy(record = record), edited)
        val file = choice.file?.takeIf { choice.usable } ?: return null
        return decodeThumbnail(file, width) { thumbnails.repair(page.pageId, file, choice.shown, fullWidth = true) }
    }

    /**
     * A page's current thumbnail: its [key] (null without a page record), its [file] if it exists,
     * what the queue [shown]s for it, and whether a thumbnail of it would show the page's
     * background file as it is now ([backgroundMatches]). [applyEdit]: the page had unsaved edits
     * when its record was read, so the thumbnail may show ink it no longer has.
     */
    private data class ThumbnailChoice(
        val key: ThumbnailKey?,
        val file: File?,
        val shown: Thumbnail?,
        val backgroundMatches: Boolean,
        val edited: Boolean,
    ) {
        val usable: Boolean get() = file != null && !edited && backgroundMatches
    }

    private fun thumbnailChoice(page: OpenPage, edited: Boolean): ThumbnailChoice {
        val key = page.record?.let {
            ThumbnailKey.of(it.updatedAt.time, page.backgroundFilePage, page.backgroundName, thumbnailTop(page.sheet, it.positionY))
        }
        val file = key?.let { thumbnailFile(context.cacheDir, page.pageId, it) }?.takeIf { it.exists() }
        val revision = page.backgroundFilePage?.let { pageDataManager.thumbnailBackgroundRevision(page.backgroundName) }
        val shown = file?.let { thumbnails.shownThumbnail(page.pageId)?.takeIf { shown -> shown.file == file } }
        return ThumbnailChoice(key, file, shown, matchesThumbnailBackground(revision, shown?.backgroundRevision), edited)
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
