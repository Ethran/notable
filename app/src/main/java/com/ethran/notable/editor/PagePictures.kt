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
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withScale
import com.ethran.notable.R
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import com.ethran.notable.editor.drawing.drawBg
import com.ethran.notable.editor.drawing.drawStrips
import com.ethran.notable.editor.utils.loadScreenPreview
import com.ethran.notable.editor.utils.loadThumbnail
import com.ethran.notable.io.PictureKey
import com.ethran.notable.screenShortSide
import com.ethran.notable.utils.ensureNotMainThread
import io.shipbook.shipbooksdk.ShipBook

// Backgrounds are rendered this much larger than the current zoom so a small zoom-in reuses the
// cached bitmap instead of re-rendering (trades a little memory/render cost for fewer reloads).
private const val BACKGROUND_ZOOM_HEADROOM = 1.2f

/**
 * What a page looks like at a viewport before its strokes are drawn, and its background: the
 * pictures of a page that need no view, only the page, a viewport and a size. Good before perfect:
 * the first picture is as close to the final one as what is at hand allows, so drawing the strokes
 * over it changes few pixels.
 */
class PagePictures(private val context: Context, private val pageDataManager: PageDataManager) {
    private val log = ShipBook.getLogger("PagePictures")

    /**
     * The picture [page] opens with at [viewport] in a view [width] x [height]: a copy of its bitmap
     * on [PageDataManager]'s shelf, read where it lies so that opening the page meanwhile still
     * finds it, or else a new bitmap drawn by [drawFirst].
     */
    fun firstPicture(page: OpenPage, viewport: PageViewport, width: Int, height: Int): Bitmap {
        ensureNotMainThread("PagePictures.firstPicture")
        val shelved = pageDataManager.shelvedBitmapToShow(page.pageId, viewport)
            ?.takeIf { it.width == width && it.height == height }
        // The copy is null if there is no memory for it: then drawn below.
        shelved?.copy(shelved.config ?: Bitmap.Config.ARGB_8888, false)?.let {
            log.d("first picture of page ${page.pageId}: its bitmap on the shelf")
            return it
        }
        return createBitmap(width, height).also { drawFirst(Canvas(it), page, viewport) }
    }

    /**
     * Draws [page] at [viewport] into an unscaled [canvas] the view's size, fast, to show until its
     * strokes are drawn: its screen preview of that viewport and of its key now ([PictureKey]) if
     * there is one, or else its background with its thumbnail over it, and the strips around its
     * sheet.
     */
    fun drawFirst(canvas: Canvas, page: OpenPage, viewport: PageViewport) {
        val canUsePreview = page.backgroundFilePage == null || pageDataManager.canUseBackgroundPreview(page.backgroundName)
        val key = page.record?.let { PictureKey.of(it.updatedAt.time, page.backgroundFilePage, page.backgroundName) }
        val preview = if (canUsePreview) {
            loadScreenPreview(context.filesDir, page.pageId, key, viewport, page.sheet, canvas.width, canvas.height)
        } else null
        if (preview != null) {
            // A preview from a view of another size (rotated) doesn't fit.
            val fits = preview.width == canvas.width && preview.height == canvas.height
            if (fits) canvas.drawBitmap(preview, 0f, 0f, Paint())
            preview.recycle()
            if (fits) {
                log.d("first picture of page ${page.pageId}: its screen preview")
                return
            }
        }

        if (page.backgroundType == BackgroundType.Native) {
            // Native backgrounds are drawn in page units, scaled by the canvas.
            canvas.withScale(viewport.zoom, viewport.zoom) { drawBackground(this, page, viewport) }
        } else
            canvas.drawColor(Color.WHITE)
        val thumbnail = if (canUsePreview) loadThumbnail(context.filesDir, page.pageId, key) else null
        thumbnail?.let { drawThumbnail(canvas, it, page.sheet, viewport) }
        val area = sheetAreaFor(page.sheet, viewport, canvas.width, canvas.height)
        if (area != IntRect(0, 0, canvas.width, canvas.height))
            drawStrips(canvas, Rect(0, 0, canvas.width, canvas.height), area, canvas.width, canvas.height)
        val from = if (thumbnail != null) "background and thumbnail" else "background"
        log.d("first picture of page ${page.pageId}: $from")
    }

    /**
     * Draws [thumbnail] where it lies on the page at [viewport] (into an unscaled [canvas]), and
     * recycles it. A thumbnail shows the page from its origin, as wide as its export: its sheet, or
     * on an infinite page the upright screen's short side, wider with ink within the export border
     * of that edge or past it ([com.ethran.notable.io.exportSize]). The file doesn't tell, so such
     * a page is drawn a little too small until its strokes are.
     */
    private fun drawThumbnail(canvas: Canvas, thumbnail: Bitmap, sheet: SheetSize?, viewport: PageViewport) {
        val pageWidth = (sheet?.width ?: screenShortSide).toFloat()
        val onPage = RectF(0f, 0f, pageWidth, pageWidth * thumbnail.height / thumbnail.width)
        canvas.withScale(viewport.zoom, viewport.zoom) {
            translate(-viewport.scroll.x, -viewport.scroll.y)
            drawBitmap(thumbnail, null, onPage, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        thumbnail.recycle()
    }

    /** Draws the background of [page] at [viewport] into [canvas], scaled to the viewport's zoom. */
    fun drawBackground(canvas: Canvas, page: OpenPage, viewport: PageViewport) {
        drawBg(
            canvas = canvas,
            backgroundType = page.backgroundType ?: BackgroundType.Native,
            background = page.backgroundName,
            scroll = viewport.scroll,
            resourceBitmap = backgroundBitmap(page, viewport.zoom),
            scale = viewport.zoom,
            sheet = page.sheet,
            repeat = false,
        )
    }

    /** Uses the cached background and requests an upgrade off Main when necessary. */
    private fun backgroundBitmap(page: OpenPage, scale: Float): Bitmap? {
        val backgroundType = page.backgroundType ?: BackgroundType.Native
        val bg = page.backgroundName
        return when {
            backgroundType == BackgroundType.Native -> null
            backgroundType is BackgroundType.Image && bg == "iris" ->
                ImageBitmap.imageResource(context.resources, R.drawable.iris).asAndroidBitmap()
            else -> page.backgroundFilePage?.let { getOrRequestBackground(page.pageId, bg, it, page.sheet, scale) }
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
