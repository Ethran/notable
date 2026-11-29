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
import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.db.PageRepository
import com.ethran.notable.data.db.PageWithData
import com.ethran.notable.data.db.getBackgroundType
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.BackgroundType.Native
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import com.ethran.notable.editor.drawing.drawTemplate
import com.ethran.notable.editor.drawing.drawImage
import com.ethran.notable.editor.drawing.StrokeRenderers
import com.ethran.notable.utils.ensureNotMainThread
import dagger.hilt.android.qualifiers.ApplicationContext
import io.shipbook.shipbooksdk.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.min

sealed class RenderTarget {
    object Full : RenderTarget()
    data class Thumbnail(val maxWidthPx: Int? = null, val maxHeightPx: Int? = null) : RenderTarget()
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

        return withContext(Dispatchers.Default) {
            val (pageWidth, pageHeight) = exportSize(data)
            // A thumbnail has its sheet's shape; on an infinite page, it shows the first screen.
            val heightPerWidth = if (data.page.sheet != null) pageHeight.toFloat() / pageWidth
            else SCREEN_HEIGHT.toFloat() / SCREEN_WIDTH
            val size = resolveRenderSize(pageWidth, pageHeight, heightPerWidth, target)

            Log.d("PageContentRenderer", "size: ${size.width}, ${size.height}, ${size.scale}")
            createBitmap(size.width, size.height).also { bitmap ->
                drawPage(
                    canvas = Canvas(bitmap),
                    data = data,
                    scroll = Offset.Zero,
                    scaleFactor = size.scale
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

    suspend fun resolveExportBackgroundType(data: PageWithData): BackgroundType {
        return data.page.notebookId?.let { bookId ->
            val pageNumber = withContext(Dispatchers.IO) {
                appRepository.getPageNumber(bookId, data.page.id)
            }
            data.page.getBackgroundType().resolveForExport(pageNumber)
        } ?: Native
    }

    suspend fun drawPage(
        canvas: Canvas,
        data: PageWithData,
        scroll: Offset,
        scaleFactor: Float
    ) {
        val resolvedBackgroundType = resolveExportBackgroundType(data)

        val pageNumber = if (resolvedBackgroundType is BackgroundType.Pdf) {
            resolvedBackgroundType.page
        } else {
            -1
        }

        val bgImage: Bitmap? = withContext(Dispatchers.IO) {
            when (resolvedBackgroundType) {
                BackgroundType.Image, BackgroundType.CoverImage, BackgroundType.AutoPdf,
                is BackgroundType.Pdf, BackgroundType.ImageRepeating -> {
                    if (resolvedBackgroundType is BackgroundType.Image && data.page.background == "iris") {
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

            data.images.forEach { drawImage(context, canvas, it, -scroll) }
            data.strokes.forEach { StrokeRenderers.current.drawStroke(canvas, it, -scroll) }
        }
    }

    /** The bitmap for [target]: a thumbnail bounded by width or height has [heightPerWidth]. */
    private fun resolveRenderSize(
        contentWidth: Int,
        contentHeight: Int,
        heightPerWidth: Float,
        target: RenderTarget,
    ): RenderSize {
        return when (target) {
            RenderTarget.Full -> RenderSize(contentWidth, contentHeight, 1f)
            is RenderTarget.Thumbnail -> {

                val width: Int
                val height: Int
                val scale: Float

                if (target.maxWidthPx != null && target.maxHeightPx == null) {
                    val w = target.maxWidthPx.coerceAtLeast(1)
                    width = w
                    height = (w * heightPerWidth).toInt()
                    scale = w.toFloat() / contentWidth.toFloat()
                } else if (target.maxHeightPx != null && target.maxWidthPx == null) {
                    val h = target.maxHeightPx.coerceAtLeast(1)
                    height = h
                    width = (h / heightPerWidth).toInt()
                    scale = h.toFloat() / contentHeight.toFloat()
                } else if (target.maxWidthPx != null && target.maxHeightPx != null) {
                    val boundedWidth = target.maxWidthPx.coerceAtLeast(1)
                    val boundedHeight = target.maxHeightPx.coerceAtLeast(1)
                    scale = min(
                        1f,
                        min(
                            boundedWidth.toFloat() / contentWidth.toFloat(),
                            boundedHeight.toFloat() / contentHeight.toFloat()
                        )
                    )
                    width = (contentWidth * scale).toInt()
                    height = (contentHeight * scale).toInt()
                } else {
                    val w = com.ethran.notable.editor.utils.THUMBNAIL_WIDTH.coerceAtLeast(1)
                    width = w
                    height = (w * heightPerWidth).toInt()
                    scale = w.toFloat() / contentWidth.toFloat()
                }

                RenderSize(width.coerceAtLeast(1), height.coerceAtLeast(1), scale)
            }
        }
    }
}
