package com.ethran.notable.editor.notebook

import android.graphics.Bitmap
import android.graphics.Rect
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.DrawnPage
import com.ethran.notable.editor.FirstPaint
import com.ethran.notable.editor.OpenPage
import com.ethran.notable.editor.drawing.ContentPainter
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import com.ethran.notable.editor.drawing.inArea
import com.ethran.notable.editor.imagesSeenFrom
import io.shipbook.shipbooksdk.ShipBook
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Gets a page of the strip shown ready to draw: loads its data, renders its background as wide as it shows, reads its
 * images and records its strokes. Until then it reads the preview that stands in for the page.
 * The suspending functions are called off the main thread.
 *
 * @param pageOf a page of the strip shown, or null if another strip is shown by now.
 * @param currentView the strip as it shows now, or null if none does. Asked for on any thread.
 */
internal class StripPageReader(
    private val pageDataManager: PageDataManager,
    private val firstPaint: FirstPaint,
    private val contentPainter: ContentPainter,
    private val pageOf: (pageId: String) -> OpenPage?,
    private val currentView: () -> StripViewport?,
) {
    private val log = ShipBook.getLogger("StripPageReader")

    /** Forgets the background of [pageId] if another app has changed its file, and has it rendered again. */
    fun checkBackground(pageId: String) = pageDataManager.revalidateReceivedBackground(pageId)

    /** Whether the page's strokes and images are in memory. */
    fun isInMemory(pageId: String): Boolean = pageDataManager.validatePageDataLoaded(pageId)

    /** Whether the page is in memory and the ink that [view] shows of it can be drawn quickly. */
    fun isReady(pageId: String, view: StripViewport): Boolean {
        if (!isInMemory(pageId)) return false
        val area = view.areaInViewOf(view.layout[pageId] ?: return false)
        return contentPainter.isRecorded(strokesIn(area, pageId))
    }

    // Chosen as they are for drawing, with the shade beside them: else a slow pen could still run then.
    private fun strokesIn(area: Rect, pageId: String): List<Stroke> = pageDataManager.getContent(pageId).inArea(area).strokes

    /**
     * Only the backgrounds of the strip's pages on the screen have to stay in memory, not those of its pages [pageIds]
     * next to it.
     */
    fun setOffScreen(pageIds: Set<String>) = pageDataManager.setOffScreen(pageIds)

    suspend fun readPreview(pageId: String): Bitmap? = pageOf(pageId)?.let { readPreview(it, currentView()?.viewport?.zoom ?: 1f) }

    /** What shows [page] at [zoom] until it is loaded, or null if there is nothing. */
    suspend fun readPreview(page: OpenPage, zoom: Float): Bitmap? = try {
        firstPaint.preview(page, zoom)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.e("Reading the preview of page ${page.pageId} failed", e)
        null
    }

    /**
     * Loads the page, and gets what shows of it ready to draw. Returns false if it couldn't be loaded: [PageDataManager]
     * has told the user then. If only the getting ready fails, the page is drawn all the same, and that reports what it lacks.
     */
    suspend fun load(pageId: String): Boolean {
        val page = pageOf(pageId) ?: return false
        try {
            pageDataManager.setBackgroundRequest(pageId, page.backgroundName, page.backgroundFilePage, renderWidth(page))
            checkBackground(pageId) // only now is it known which one it is, if the page wasn't in memory
            pageDataManager.requestPageLoadJoin(pageId)
            // As wide as the page is drawn by now.
            page.backgroundFilePage?.let { pageDataManager.renderBackground(pageId, page.backgroundName, it, renderWidth(page)) }
            prepareInView(pageId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e("Getting page $pageId ready failed", e)
        }
        return isInMemory(pageId)
    }

    /**
     * Reads the images in view and records the strokes there before the page is shown: without its images it would be
     * drawn twice, and slow pens would hold the main thread up. The view may move meanwhile: then once more.
     */
    private suspend fun prepareInView(pageId: String) {
        do {
            val view = currentView() ?: return
            val area = drawnPage(pageId, view)?.areaInView ?: return
            val strokes = strokesIn(area, pageId)
            coroutineScope {
                launch {
                    val images = pageDataManager.getImagesInRectangle(area, pageId).orEmpty()
                    contentPainter.readImages(images, view.viewport.zoom)
                }
                contentPainter.recordStrokes(listOf(strokes to area))
            }
        } while (currentView() !== view)
    }

    /** Gets all of the loaded pages [pageIds] ready, the nearest to the view first, so that a scroll is quick. */
    suspend fun prepareAhead(pageIds: Set<String>) {
        val view = currentView() ?: return
        // In the order they are drawn in: if not all that is in view fits in memory, both choose the same strokes.
        val pages = pageIds.sortedBy { view.layout[it]?.index }.mapNotNull { drawnPage(it, view) }
        // Together, as they share the memory.
        val images = pages.imagesSeenFrom(view.viewport) { pageDataManager.getImages(it.page.pageId) }
        contentPainter.readOtherImages(images, view.viewport.zoom, view.viewport.toPage(Rect(0, 0, view.size.width, view.size.height)))
        contentPainter.recordAndMergeStrokes(pages.map { pageDataManager.getStrokes(it.page.pageId) to it.areaInView })
    }

    /** Page [pageId] as [view] shows it, or null if another strip is shown by now. */
    private fun drawnPage(pageId: String, view: StripViewport): DrawnPage? {
        val placed = view.layout[pageId] ?: return null
        return DrawnPage(pageOf(pageId) ?: return null, view.viewportOf(placed), view.size, view.isOnScreen(placed))
    }

    // Zoomed in, a background takes tens of megabytes. So one next to the screen is rendered for no zoom, until it shows.
    private fun renderWidth(page: OpenPage): Int {
        val view = currentView()
        val zoom = view?.viewport?.zoom ?: 1f
        val isOnScreen = view?.let { drawnPage(page.pageId, it) }?.isOnScreen == true
        return backgroundRenderWidth(page.sheet, if (isOnScreen) zoom else zoom.coerceAtMost(1f))
    }
}
