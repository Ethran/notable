package com.ethran.notable.editor.notebook

import android.graphics.Rect
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.db.Image
import com.ethran.notable.editor.OpenPage
import com.ethran.notable.editor.drawing.ContentPainter
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import com.ethran.notable.editor.utils.offsetImage
import io.shipbook.shipbooksdk.ShipBook
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Gets a page of the strip shown ready to draw: loads its data, renders its background as wide as it shows, reads its
 * images and records its strokes.
 *
 * @param pageOf a page of the strip shown, or null if another strip is shown by now.
 * @param currentView the strip as it shows now, or null if none does. Asked for on any thread.
 */
internal class StripPageReader(
    private val pageDataManager: PageDataManager,
    private val contentPainter: ContentPainter,
    private val pageOf: (pageId: String) -> OpenPage?,
    private val currentView: () -> StripViewport?,
) : PageReader {
    private val log = ShipBook.getLogger("StripPageReader")

    override fun isLoaded(pageId: String): Boolean = pageDataManager.validatePageDataLoaded(pageId)

    override suspend fun load(pageId: String): Boolean {
        val page = pageOf(pageId) ?: return false
        return try {
            pageDataManager.setBackgroundRequest(pageId, page.backgroundName, page.backgroundFilePage, renderWidth(page))
            if (page.backgroundFilePage != null) pageDataManager.revalidateReceivedBackground(pageId)
            pageDataManager.requestPageLoadJoin(pageId)
            // As wide as the page is drawn by now.
            page.backgroundFilePage?.let { pageDataManager.renderBackground(pageId, page.backgroundName, it, renderWidth(page)) }
            prepareInView(pageId)
            isLoaded(pageId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e("Loading page $pageId failed", e)
            false
        }
    }

    /**
     * Reads the images in view and records the strokes there before the page is shown: without its images it would be
     * drawn twice, and slow pens would hold the main thread up. The view may move meanwhile: then once more.
     */
    private suspend fun prepareInView(pageId: String) {
        do {
            val view = currentView() ?: return
            val area = view.areaOn(view.layout[pageId] ?: return)
            val strokes = pageDataManager.getStrokesInRectangle(area, pageId, byBounds = true).orEmpty()
            coroutineScope {
                launch {
                    val images = pageDataManager.getImagesInRectangle(area, pageId).orEmpty()
                    contentPainter.readImages(images, view.viewport.zoom)
                }
                contentPainter.recordStrokes(listOf(strokes to area))
            }
        } while (currentView() !== view)
    }

    override suspend fun prepareAhead(pageIds: Set<String>) {
        val view = currentView() ?: return
        // In the order they are drawn in: if not all that is in view fits in memory, both choose the same strokes.
        val pages = pageIds.mapNotNull { view.layout[it] }.sortedBy { it.index }
        // Together, as they share the memory.
        val images = pages.flatMap { page -> pageDataManager.getImages(page.pageId).map { view.onFocusPage(it, page) } }
        contentPainter.readOtherImages(images, view.viewport.zoom, view.areaOn(view.focus))
        contentPainter.recordAndMergeStrokes(pages.map { pageDataManager.getStrokes(it.pageId) to view.areaOn(it) })
    }

    /** What this view shows, in the coordinates of [page]. */
    private fun StripViewport.areaOn(page: PlacedPage): Rect = viewportOf(page).toPage(Rect(0, 0, size.width, size.height))

    /** [image] of [page] where it is, but in the coordinates of the page in focus. */
    private fun StripViewport.onFocusPage(image: Image, page: PlacedPage): Image =
        offsetImage(image, viewport.scroll - viewportOf(page).scroll)

    private fun renderWidth(page: OpenPage) = backgroundRenderWidth(page.sheet, currentView()?.viewport?.zoom ?: 1f)
}
