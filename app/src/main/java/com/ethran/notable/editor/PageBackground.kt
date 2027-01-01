package com.ethran.notable.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.res.imageResource
import com.ethran.notable.R
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import com.ethran.notable.editor.drawing.drawBg

// Leave room for a small zoom-in before another decode is needed.
private const val BACKGROUND_ZOOM_HEADROOM = 1.2f

internal class PageBackground(context: Context, private val pageDataManager: PageDataManager) {
    private val iris by lazy { ImageBitmap.imageResource(context.resources, R.drawable.iris).asAndroidBitmap() }

    fun drawReady(canvas: Canvas, page: OpenPage, viewport: PageViewport) =
        draw(canvas, page, viewport) { path, pageNumber -> pageDataManager.readyBackground(path, pageNumber) }

    /** Draws a background as it is by now. With [render] a file is rendered as wide as it shows, if it isn't yet. */
    fun drawForEditor(canvas: Canvas, page: OpenPage, viewport: PageViewport, render: Boolean = true) =
        draw(canvas, page, viewport) { path, pageNumber ->
            val widths = widthsFor(page, viewport)
            pageDataManager.backgroundForDraw(page.pageId, path, pageNumber, widths.first, widths.last, render)
        }

    /** Draws a background that needs no file, and plain paper for one that does. */
    fun drawWithoutFile(canvas: Canvas, page: OpenPage, viewport: PageViewport) =
        draw(canvas, page, viewport) { _, _ -> null }

    /** Renders what [drawForEditor] needs at [viewport], if it isn't there yet, and waits for it. */
    suspend fun prepareForEditor(page: OpenPage, viewport: PageViewport) {
        val filePage = page.backgroundFilePage ?: return
        val widths = widthsFor(page, viewport)
        pageDataManager.renderBackground(page.pageId, page.backgroundName, filePage, widths.first, widths.last)
    }

    /** From how wide a render of [page]'s background has to be at [viewport] to how wide a new one is made. */
    private fun widthsFor(page: OpenPage, viewport: PageViewport): IntRange {
        val zoom = viewport.zoom
        val renderScale = (zoom * BACKGROUND_ZOOM_HEADROOM).coerceAtLeast(zoom + 0.1f)
        return backgroundRenderWidth(page.sheet, zoom)..backgroundRenderWidth(page.sheet, renderScale)
    }
    private inline fun draw(
        canvas: Canvas,
        page: OpenPage,
        viewport: PageViewport,
        fileBitmap: (String, Int) -> Bitmap?,
    ) {
        val type = page.backgroundType ?: BackgroundType.Native
        val path = page.backgroundName
        val bitmap = when {
            type.isBuiltInImage(path) -> iris
            else -> page.backgroundFilePage?.let { fileBitmap(path, it) }
        }
        drawBg(canvas, type, path, page.sheet, viewport.scroll, bitmap, viewport.zoom, type is BackgroundType.ImageRepeating)
    }
}
