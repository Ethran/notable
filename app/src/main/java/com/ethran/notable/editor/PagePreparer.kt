package com.ethran.notable.editor

import android.graphics.Rect
import androidx.annotation.MainThread
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.db.Image
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.drawing.ContentPainter
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

// How long a redraw at another zoom waits for what it shows from files: its background and images. Without that the
// page is drawn twice: blurry, then sharp.
private const val FILES_WAIT_MS = 200L

/**
 * Gets ready what the page a view shows is drawn with, on other threads, so that a draw doesn't wait for it: the
 * recordings of its strokes' slow pens, its background and its images.
 *
 * @param openPage the page shown.
 */
internal class PagePreparer(
    private val scope: CoroutineScope,
    private val openPage: StateFlow<OpenPage>,
    private val viewportController: ViewportController,
    private val pageDataManager: PageDataManager,
    private val contentPainter: ContentPainter,
    private val pageBackground: PageBackground,
) {
    private val log = ShipBook.getLogger("PagePreparer")

    private var imageJobs = emptyList<Job>()
    val isReadingImages: Boolean get() = imageJobs.any { it.isActive }

    /** Gets [page] ready to be drawn at [viewport] with all it has, however long that takes. */
    @MainThread
    suspend fun prepareFullDraw(page: OpenPage, viewport: PageViewport): Unit = coroutineScope {
        launch { prepareFiles(page, viewport) }
        recordStrokes(page, viewport)
    }

    /**
     * Waits for the background of [page], shown from the shelf with its ink already: it takes input sooner, as it
     * doesn't wait for its images and recordings.
     */
    @MainThread
    suspend fun prepareShelvedPage(page: OpenPage, viewport: PageViewport) {
        // A draw since may have asked for the images, to be repeated with them.
        if (!isReadingImages) readImages(page.pageId, viewport)
        pageBackground.prepareForEditor(page, viewport)
    }

    /**
     * Gets ready what the shown page needs to be drawn at [target]: its strokes and, for [FILES_WAIT_MS]
     * at most, its background and images. Those may come later: they then redraw the page.
     */
    suspend fun prepareRedraw(target: PageViewport) {
        val page = openPage.value
        val viewport = viewportController.withinLimits(target)
        try {
            coroutineScope {
                if (!isInputWaiting) filesWait = launch {
                    val _ = withTimeoutOrNull(FILES_WAIT_MS) { prepareFiles(page, viewport) }
                }
                recordStrokes(page, viewport)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e("Preparing page ${page.pageId} for $target failed", e)
        }
    }

    private var filesWait: Job? = null

    /**
     * Whether there is newer input to show. A redraw, under way or yet to start, then goes on without
     * waiting for its background and images. Main thread only.
     */
    var isInputWaiting = false
        set(value) {
            field = value
            if (value) filesWait?.cancel()
        }

    /** Records and merges all strokes of [pageId], so that scrolling to them doesn't wait for slow pens. */
    suspend fun recordAndMergeStrokes(pageId: String) {
        val inView = viewportController.areaInView(viewportController.viewport.value)
        contentPainter.recordAndMergeStrokes(pageDataManager.getStrokes(pageId), inView)
    }

    /** Records [page]'s strokes in view at [viewport]: a draw would run their slow pens on the main thread. */
    private suspend fun recordStrokes(page: OpenPage, viewport: PageViewport) = withContext(Dispatchers.Default) {
        val area = viewportController.areaInView(viewport)
        val strokes = pageDataManager.getStrokesInRectangle(area, page.pageId, byBounds = true)
        contentPainter.recordStrokes(strokes.orEmpty(), area)
    }

    /** Gets ready what [page] shows from files at [viewport]: its background, and its images in view. */
    @MainThread
    private suspend fun prepareFiles(page: OpenPage, viewport: PageViewport) = coroutineScope {
        launch { pageBackground.prepareForEditor(page, viewport) }
        readImages(page.pageId, viewport).join()
    }

    fun stopReadingImages() = imageJobs.forEach { it.cancel() }

    /**
     * Starts to read [pageId]'s images for [viewport], instead of those for the view before: first the ones in
     * view, after which it calls [whenRead], then the others. Returns the job of those in view, which goes on
     * when nobody waits for it any more.
     */
    @IgnorableReturnValue
    @MainThread
    private fun readImages(pageId: String, viewport: PageViewport, whenRead: suspend () -> Unit = {}): Job {
        stopReadingImages()
        val inView = scope.launch(Dispatchers.Main) {
            contentPainter.readImages(imagesInView(pageId, viewport), viewport.zoom)
            whenRead()
        }
        val others = scope.launch(Dispatchers.Main) {
            inView.join()
            val area = viewportController.areaInView(viewport)
            contentPainter.readOtherImages(pageDataManager.getImages(pageId), viewport.zoom, area)
        }
        imageJobs = listOf(inView, others)
        return inView
    }

    private fun imagesInView(pageId: String, viewport: PageViewport): List<Image> =
        pageDataManager.getImagesInRectangle(viewportController.areaInView(viewport), pageId).orEmpty()

    /**
     * Whether a draw of [screenArea] lacks images that aren't read yet, or pixels of them. They are then read,
     * and come with a redraw.
     */
    @IgnorableReturnValue
    @MainThread
    fun readMissingImages(screenArea: Rect): Boolean {
        val at = viewportController.viewport.value
        val pageId = openPage.value.pageId
        val lacksImages = contentPainter.lacksImages(imagesInView(pageId, at), at.zoom, at.toPage(screenArea))
        if (lacksImages) readImages(pageId, at) { CanvasEventBus.forceUpdate.emit(Unit) }
        return lacksImages
    }
}
