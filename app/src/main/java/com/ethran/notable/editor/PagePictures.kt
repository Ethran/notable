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
import com.ethran.notable.editor.utils.loadPagePicture
import com.ethran.notable.io.PictureKey
import com.ethran.notable.io.ThumbnailGeneratorEntryPoint
import dagger.hilt.EntryPoints
import com.ethran.notable.io.pictureTop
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
    private val thumbnails by lazy {
        EntryPoints.get(context.applicationContext, ThumbnailGeneratorEntryPoint::class.java).thumbnailGenerator()
    }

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
     * strokes are drawn: its background, its picture of its key now over it ([loadPagePicture]), and
     * the strips around its sheet. Without a picture of its key now, only its background, as far as
     * it is ready (nothing is asked for): an outdated picture would show what the page no longer
     * has.
     */
    fun drawFirst(canvas: Canvas, page: OpenPage, viewport: PageViewport) {
        val canUsePictures = page.backgroundFilePage == null || pageDataManager.canUseBackgroundPreview(page.backgroundName)
        val key = page.record?.let {
            PictureKey.of(it.updatedAt.time, page.backgroundFilePage, page.backgroundName, pictureTop(page.sheet, it.positionY))
        }
        val start = System.currentTimeMillis()
        val picture = if (canUsePictures) loadPagePicture(context.filesDir, page.pageId, key) { file, modified ->
            thumbnails.discardBroken(page.pageId, file, modified)
        } else null
        canvas.drawColor(Color.WHITE)
        // A picture covers a file background (a native one only where the page is), so that is
        // drawn only without one. Backgrounds are drawn in page units, scaled by the canvas.
        if (page.backgroundType == BackgroundType.Native || picture == null)
            canvas.withScale(viewport.zoom, viewport.zoom) { drawBackground(this, page, viewport, request = false) }
        val width = picture?.width
        picture?.let { drawPicture(canvas, it, page.sheet, viewport, key?.top ?: 0) }
        val area = sheetAreaFor(page.sheet, viewport, canvas.width, canvas.height)
        if (area != IntRect(0, 0, canvas.width, canvas.height))
            drawStrips(canvas, Rect(0, 0, canvas.width, canvas.height), area, canvas.width, canvas.height)
        val from = if (width != null) "its picture, $width px wide" else "its background"
        log.d("first picture of page ${page.pageId}: $from, in ${System.currentTimeMillis() - start} ms")
    }

    /**
     * Draws [picture] where it lies on the page at [viewport] (into an unscaled [canvas]), and
     * recycles it. A picture shows the page from [top] down (its key's), as wide as its export:
     * its sheet, or on an infinite page the upright screen's short side, wider with ink within the
     * export border of that edge or past it ([com.ethran.notable.io.exportSize]). The file doesn't
     * tell, so such a page is drawn a little too small until its strokes are.
     */
    private fun drawPicture(canvas: Canvas, picture: Bitmap, sheet: SheetSize?, viewport: PageViewport, top: Int) {
        val pageWidth = (sheet?.width ?: screenShortSide).toFloat()
        val onPage = RectF(0f, top.toFloat(), pageWidth, top + pageWidth * picture.height / picture.width)
        canvas.withScale(viewport.zoom, viewport.zoom) {
            translate(-viewport.scroll.x, -viewport.scroll.y)
            drawBitmap(picture, null, onPage, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        picture.recycle()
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
            repeat = false,
        )
    }

    /** Uses the cached background, and with [request] requests an upgrade off Main when necessary. */
    private fun backgroundBitmap(page: OpenPage, scale: Float, request: Boolean): Bitmap? {
        val backgroundType = page.backgroundType ?: BackgroundType.Native
        val bg = page.backgroundName
        return when {
            backgroundType == BackgroundType.Native -> null
            backgroundType is BackgroundType.Image && bg == "iris" ->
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
