package com.ethran.notable.editor

import android.graphics.Rect
import androidx.annotation.MainThread
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.db.Image
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.drawing.ContentPainter
import com.ethran.notable.editor.notebook.ShownPage
import com.ethran.notable.editor.notebook.VerticalNotebook
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds

// How long a redraw at another zoom waits for what it shows from files: its background and images. Without that the
// page is drawn twice: blurry, then sharp.
private const val FILES_WAIT_MS = 200L

/**
 * Gets ready what the page a view shows is drawn with, on other threads, so that a draw doesn't wait for it: the
 * recordings of its strokes' slow pens, its background and its images. In a strip, those of every page drawn.
 */
internal class PagePreparer(
    private val scope: CoroutineScope,
    private val pageDataManager: PageDataManager,
    private val contentPainter: ContentPainter,
    private val pageBackground: PageBackground,
    private val vertical: VerticalNotebook,
) {
    private val log = ShipBook.getLogger("PagePreparer")

    private var imageJobs = emptyList<Job>()
    val isReadingImages: Boolean get() = imageJobs.any { it.isActive }

    /**
     * The pages whose ink a draw of [toDraw] shows: its own, or those of the strip that are in, also next to the
     * screen.
     */
    @MainThread
    private fun drawnPages(toDraw: PageToDraw): List<ShownPage> =
        toDraw.strip?.let(vertical::drawnPages) ?: listOf(ShownPage(toDraw.page.pageId, toDraw.viewport))

    /** The part of this page that the view shows, in its coordinates. */
    private fun ShownPage.areaInView(toDraw: PageToDraw): Rect =
        viewport.toPage(Rect(0, 0, toDraw.viewSize.width, toDraw.viewSize.height))

    /** Gets all ready that a draw of [toDraw] needs, however long that takes. */
    @MainThread
    suspend fun prepareFullDraw(toDraw: PageToDraw): Unit = coroutineScope {
        launch { prepareFiles(toDraw) }
        recordStrokes(toDraw)
    }

    /**
     * Waits for the background of [toDraw], shown from the shelf with its ink already: it takes input sooner, as it
     * doesn't wait for its images and recordings.
     */
    @MainThread
    suspend fun prepareShelvedPage(toDraw: PageToDraw) {
        // A draw since may have asked for the images, to be repeated with them.
        if (!isReadingImages) readImages(toDraw)
        pageBackground.prepareForEditor(toDraw.page, toDraw.viewport)
    }

    /**
     * Gets ready what a page shown already needs to be drawn anew: its strokes and, for [FILES_WAIT_MS]
     * at most, its background and images. Those may come later: they then redraw the page.
     */
    @MainThread
    suspend fun prepareRedraw(toDraw: PageToDraw) {
        try {
            coroutineScope {
                if (!isInputWaiting) filesWait = launch {
                    val _ = withTimeoutOrNull(FILES_WAIT_MS.milliseconds) { prepareFiles(toDraw) }
                }
                recordStrokes(toDraw)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e("Preparing page ${toDraw.page.pageId} for ${toDraw.viewport} failed", e)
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

    /**
     * Records and merges all strokes of a page by itself, so that scrolling to them doesn't wait for slow pens. Those of
     * a strip's pages are as they are read.
     */
    suspend fun recordAndMergeStrokes(toDraw: PageToDraw) = withContext(Dispatchers.Default) {
        contentPainter.recordAndMergeStrokes(listOf(pageDataManager.getStrokes(toDraw.page.pageId) to toDraw.areaInView))
    }

    /** Records the strokes in view: a draw would run their slow pens on the main thread. */
    @MainThread
    private suspend fun recordStrokes(toDraw: PageToDraw) {
        val pages = drawnPages(toDraw)
        withContext(Dispatchers.Default) {
            contentPainter.recordStrokes(pages.map {
                val area = it.areaInView(toDraw)
                pageDataManager.getStrokesInRectangle(area, it.pageId, byBounds = true).orEmpty() to area
            })
        }
    }

    /** Gets ready what shows from files: backgrounds, and the images in view. */
    @MainThread
    private suspend fun prepareFiles(toDraw: PageToDraw) = coroutineScope {
        launch {
            if (toDraw.strip != null) vertical.prepareBackgrounds(toDraw.strip)
            else pageBackground.prepareForEditor(toDraw.page, toDraw.viewport)
        }
        readImages(toDraw).join()
    }

    fun stopReadingImages() = imageJobs.forEach { it.cancel() }

    /**
     * Starts to read the images of [toDraw], instead of those for the view before: first the ones in
     * view, after which it calls [whenRead], then the others. Returns the job of those in view, which goes on
     * when nobody waits for it any more.
     */
    @IgnorableReturnValue
    @MainThread
    private fun readImages(toDraw: PageToDraw, whenRead: suspend () -> Unit = {}): Job {
        stopReadingImages()
        val inView = scope.launch(Dispatchers.Main) {
            contentPainter.readImages(imagesInView(toDraw), toDraw.viewport.zoom)
            whenRead()
        }
        val others = scope.launch(Dispatchers.Main) {
            inView.join()
            val images = imagesOf(toDraw) { pageDataManager.getImages(it.pageId) }
            contentPainter.readOtherImages(images, toDraw.viewport.zoom, toDraw.areaInView)
        }
        imageJobs = listOf(inView, others)
        return inView
    }

    @MainThread
    private fun imagesInView(toDraw: PageToDraw): List<Image> =
        imagesOf(toDraw) { pageDataManager.getImagesInRectangle(it.areaInView(toDraw), it.pageId).orEmpty() }

    /** The [images] of every page that a draw of [toDraw] shows, in the coordinates of its own one. */
    @MainThread
    private inline fun imagesOf(toDraw: PageToDraw, images: (ShownPage) -> List<Image>): List<Image> {
        val all = drawnPages(toDraw).flatMap(images)
        return toDraw.strip?.run { layout.inCoordinatesOf(focus, PageContent(images = all)).images } ?: all
    }

    /**
     * Whether a draw of [toDraw] in [screenArea] lacks images that aren't read yet, or pixels of them. They are then read,
     * and come with a redraw.
     */
    @IgnorableReturnValue
    @MainThread
    fun readMissingImages(toDraw: PageToDraw, screenArea: Rect): Boolean {
        val at = toDraw.viewport
        val lacksImages = contentPainter.lacksImages(imagesInView(toDraw), at.zoom, at.toPage(screenArea))
        if (lacksImages) {
            val pageIds = drawnPages(toDraw).mapTo(HashSet()) { it.pageId }
            readImages(toDraw) { CanvasEventBus.forceUpdate.emit(pageIds) }
        }
        return lacksImages
    }
}
