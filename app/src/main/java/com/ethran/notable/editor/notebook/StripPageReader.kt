package com.ethran.notable.editor.notebook

import android.graphics.Bitmap
import android.graphics.Rect
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.db.Image
import com.ethran.notable.editor.FirstPaint
import com.ethran.notable.editor.OpenPage
import com.ethran.notable.editor.drawing.ContentPainter
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import io.shipbook.shipbooksdk.ShipBook
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Previews read at a time. The pages' own loads run meanwhile.
private val reading = Dispatchers.IO.limitedParallelism(2)

/**
 * Gets a page of the strip shown ready to draw: loads its data, renders its background as wide as it shows, reads
 * its images and records its strokes. Until then it reads the preview that stands in for the page.
 *
 * @param pageOf a page of the strip shown, or null if another strip is shown by now.
 * @param viewport the strip as it shows now, or null if none does. Asked for on any thread.
 */
internal class StripPageReader(
    private val pageDataManager: PageDataManager,
    private val firstPaint: FirstPaint,
    private val contentPainter: ContentPainter,
    private val pageOf: (pageId: String) -> OpenPage?,
    private val viewport: () -> StripViewport?,
) : PageReader {
    private val log = ShipBook.getLogger("StripPageReader")

    override fun isLoaded(pageId: String): Boolean = pageDataManager.validatePageDataLoaded(pageId)

    override fun isEdited(pageId: String): Boolean = pageDataManager.hasUnsavedContent(pageId)

    override suspend fun load(pageId: String) {
        val page = pageOf(pageId) ?: return
        try {
            pageDataManager.setBackgroundRequest(
                pageId, page.backgroundName, page.backgroundFilePage, renderWidth(page),
            )
            if (page.backgroundFilePage != null) pageDataManager.revalidateReceivedBackground(pageId)
            pageDataManager.requestPageLoadJoin(pageId)
            // Rendered here, off the main thread, as wide as the page is drawn by now.
            page.backgroundFilePage?.let {
                pageDataManager.renderBackground(pageId, page.backgroundName, it, renderWidth(page))
            }
            prepareInView(pageId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The page takes edits all the same, as one shown by itself does.
            log.e("Loading page $pageId failed", e)
        }
    }

    /**
     * Reads the images in view and records the strokes there before the page is shown: without its images it would
     * be drawn twice, and drawing strokes for the first time would hold the main thread up. A scroll may go on
     * meanwhile, so until the view has stayed where it is.
     */
    private suspend fun prepareInView(pageId: String) {
        do {
            val view = viewport() ?: return
            val shown = view.areaOn(view.layout[pageId] ?: return)
            val strokes = pageDataManager.getStrokesInRectangle(shown, pageId, byBounds = true).orEmpty()
            coroutineScope {
                launch {
                    val images = pageDataManager.getImagesInRectangle(shown, pageId).orEmpty()
                    contentPainter.readImages(images, view.viewport.zoom)
                }
                contentPainter.recordStrokes(listOf(strokes to shown))
            }
        } while (viewport() !== view)
    }

    override suspend fun prepareAhead(pageIds: Set<String>) {
        val view = viewport() ?: return
        readImages(view, pageIds)
        // In the order they are drawn in: if not all that is in view fits in memory, both choose the same strokes.
        val pages = pageIds.mapNotNull { view.layout[it] }.sortedBy { it.index }
        contentPainter.recordAndMergeStrokes(pages.map { pageDataManager.getStrokes(it.pageId) to view.areaOn(it) })
    }

    /** Reads the images of the loaded pages [pageIds]: those [view] shows, then what fits of the others. Together, as they share the memory. */
    suspend fun readImages(view: StripViewport, pageIds: Collection<String>) {
        fun together(images: List<Image>) = view.layout.inCoordinatesOf(view.focus, PageContent(images = images)).images
        val inView = pageIds.mapNotNull { view.layout[it] }
            .flatMap { pageDataManager.getImagesInRectangle(view.areaOn(it), it.pageId).orEmpty() }
        contentPainter.readImages(together(inView), view.viewport.zoom)
        val all = pageIds.flatMap(pageDataManager::getImages)
        contentPainter.readOtherImages(together(all), view.viewport.zoom, view.areaOn(view.focus))
    }

    override suspend fun readPreview(pageId: String, width: Int, wait: Boolean): Bitmap? =
        pageOf(pageId)?.let { readPreview(it, width, wait) }

    /** [FirstPaint.preview], or null if reading it failed: the page then shows as blank paper until it is loaded. */
    suspend fun readPreview(page: OpenPage, width: Int, wait: Boolean): Bitmap? = try {
        withContext(reading) { firstPaint.preview(page, width, wait) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.e("Reading the preview of page ${page.pageId} failed", e)
        null
    }

    /** What this view shows, in the coordinates of [page]. */
    private fun StripViewport.areaOn(page: PlacedPage): Rect = viewportOf(page).toPage(Rect(0, 0, size.width, size.height))

    private fun renderWidth(page: OpenPage) = backgroundRenderWidth(page.sheet, viewport()?.viewport?.zoom ?: 1f)
}
