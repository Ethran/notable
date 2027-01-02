package com.ethran.notable.io

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.res.imageResource
import androidx.core.graphics.createBitmap
import com.ethran.notable.R
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.PageRepository
import com.ethran.notable.data.db.PageWithData
import com.ethran.notable.data.db.getBackgroundType
import com.ethran.notable.data.db.imageAddress
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.BackgroundType.Native
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import com.ethran.notable.editor.drawing.drawTemplate
import com.ethran.notable.editor.drawing.StrokeRenderers
import com.ethran.notable.editor.drawing.drawContent
import com.ethran.notable.editor.notebook.NotebookStrip
import com.ethran.notable.screenLongSide
import com.ethran.notable.screenShortSide
import com.ethran.notable.utils.ensureNotMainThread
import dagger.hilt.android.qualifiers.ApplicationContext
import io.shipbook.shipbooksdk.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

sealed class RenderTarget {
    data object Full : RenderTarget()
    /**
     * The page scaled to [width] pixels wide: its sheet, or on an infinite page the screen from
     * [top] down, held upright.
     */
    data class Thumbnail(val width: Int, val top: Int = 0) : RenderTarget()
}

@Singleton
class PageContentRenderer @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val pageRepo: PageRepository,
    private val appRepository: AppRepository
) {

    suspend fun renderPageBitmap(pageId: String, target: RenderTarget): Bitmap {
        ensureNotMainThread("PageContentRenderer")
        val data = loadPageContent(pageId) ?: throw IllegalArgumentException("Page with id $pageId not found")
        return renderPageBitmap(data, target)
    }

    /**
     * Renders [data], a page as loaded at one moment, so the result shows exactly that: with
     * [resolvedBackground] if given (resolved for export), else the background it resolves to now.
     */
    suspend fun renderPageBitmap(
        data: PageWithData,
        target: RenderTarget,
        resolvedBackground: BackgroundType? = null,
    ): Bitmap {
        ensureNotMainThread("PageContentRenderer")
        return withContext(Dispatchers.Default) {
            val size = when (target) {
                RenderTarget.Full -> exportSize(data).let { [width, height] -> RenderSize(width, height, 1f) }
                is RenderTarget.Thumbnail -> {
                    // A thumbnail shows its sheet; on an infinite page, one screen held upright,
                    // however far the ink reaches.
                    val [shownWidth, shownHeight] = data.page.sheet?.let { it.width to it.height }
                        ?: (screenShortSide to screenLongSide)
                    val height = (target.width.toLong() * shownHeight / shownWidth).toInt().coerceAtLeast(1)
                    RenderSize(target.width, height, target.width.toFloat() / shownWidth)
                }
            }

            Log.d("PageContentRenderer", "size: ${size.width}, ${size.height}, ${size.scale}")
            createBitmap(size.width, size.height).also { bitmap ->
                drawPage(
                    canvas = Canvas(bitmap),
                    data = data,
                    scroll = if (target is RenderTarget.Thumbnail) Offset(0f, target.top.toFloat()) else Offset.Zero,
                    scaleFactor = size.scale,
                    resolvedBackground = resolvedBackground,
                    // An edit of the page next to it doesn't make a thumbnail out of date.
                    ownContentOnly = target is RenderTarget.Thumbnail,
                )
            }
        }
    }

    private data class RenderSize(
        val width: Int,
        val height: Int,
        val scale: Float
    )

    suspend fun loadPageContent(pageId: String): PageWithData? = withContext(Dispatchers.IO) {
        pageRepo.getWithDataById(pageId)
    }

    /**
     * The background [data]'s page is drawn with. A page outside a notebook keeps its own (an image,
     * a PDF page), as in the editor; only an automatic PDF page needs a notebook to pick its page.
     */
    suspend fun resolveExportBackgroundType(data: PageWithData): BackgroundType {
        val pageNumber = data.page.notebookId?.let { bookId ->
            withContext(Dispatchers.IO) { appRepository.getPageNumber(bookId, data.page.id) }
        }
        return data.page.getBackgroundType().resolveForExport(pageNumber)
    }

    /**
     * What an export of [data]'s page shows, in the order the editor draws it: its own ink, and if its notebook
     * scrolls as one strip, the ink that runs over onto it from the page before and the page after.
     */
    private suspend fun exportedContent(data: PageWithData): List<PageContent> = withContext(Dispatchers.IO) {
        val own = PageContent(data.strokes, data.images)
        val layout = if (GlobalAppSettings.current.verticalNotebooks)
            NotebookStrip.of(data.page.id, appRepository, shown = null)?.layout else null
        val page = layout?.get(data.page.id) ?: return@withContext listOf(own)
        (page.index - 1..page.index + 1).mapNotNull(layout.pages::getOrNull).map {
            if (it == page) own
            else layout.inCoordinatesOf(page, appRepository.contentBetween(it.pageId, page.top - it.top, page.bottom - it.top))
        }
    }

    /** Draws [data]'s page as an export shows it, or with [ownContentOnly] without what runs over from the pages next to it. */
    suspend fun drawPage(
        canvas: Canvas,
        data: PageWithData,
        scroll: Offset,
        scaleFactor: Float,
        resolvedBackground: BackgroundType? = null,
        ownContentOnly: Boolean = false,
    ) {
        val shown = if (ownContentOnly) listOf(PageContent(data.strokes, data.images)) else exportedContent(data)
        val resolvedBackgroundType = resolvedBackground ?: resolveExportBackgroundType(data)

        val pageNumber = if (resolvedBackgroundType is BackgroundType.Pdf) {
            resolvedBackgroundType.page
        } else {
            -1
        }

        val bgImage: Bitmap? = withContext(Dispatchers.IO) {
            when (resolvedBackgroundType) {
                BackgroundType.Image, BackgroundType.CoverImage, BackgroundType.AutoPdf,
                is BackgroundType.Pdf, BackgroundType.ImageRepeating -> {
                    if (resolvedBackgroundType.isBuiltInImage(data.page.background)) {
                        val resId = R.drawable.iris
                        ImageBitmap.imageResource(context.resources, resId).asAndroidBitmap()
                    } else {
                        loadBackgroundBitmap(
                            data.page.background, pageNumber,
                            backgroundRenderWidth(data.page.sheet, scaleFactor),
                        )
                    }
                }

                Native -> null
            }
        }

        withContext(Dispatchers.Default) {
            canvas.scale(scaleFactor, scaleFactor)
            // A page with a sheet shows its sheet only, also on an output rounded up a little taller.
            data.page.sheet?.let { canvas.clipRect(-scroll.x, -scroll.y, it.width - scroll.x, it.height - scroll.y) }

            drawTemplate(
                canvas = canvas,
                backgroundType = resolvedBackgroundType,
                background = data.page.background,
                sheet = data.page.sheet,
                scroll = scroll,
                resourceBitmap = bgImage,
                scale = scaleFactor,
                repeat = resolvedBackgroundType is BackgroundType.ImageRepeating
            )

            for (content in shown) drawContent(
                canvas,
                content,
                scroll,
                bitmapOf = { image -> image.uri?.let { uriToBitmap(context, imageAddress(it)) } },
                drawStrokes = { onto, strokes, offset ->
                    strokes.forEach { StrokeRenderers.current.drawStroke(onto, it, offset) }
                },
            )
        }
    }
}
