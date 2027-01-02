package com.ethran.notable.editor

import android.graphics.Rect
import androidx.annotation.MainThread
import androidx.compose.ui.geometry.Offset
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.db.Image
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.drawing.ContentPainter
import com.ethran.notable.editor.utils.offsetImage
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
 * recordings of its strokes' slow pens, its background and its images. In a notebook's strip, those of every
 * loaded page.
 */
internal class PagePreparer(
    private val scope: CoroutineScope,
    private val pageDataManager: PageDataManager,
    private val contentPainter: ContentPainter,
    private val pageBackground: PageBackground,
) {
    private val log = ShipBook.getLogger("PagePreparer")

    private var imageJobs = emptyList<Job>()
    val isReadingImages: Boolean get() = imageJobs.any { it.isActive }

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

    /** Records and merges all strokes of the page, so that scrolling to them doesn't wait for slow pens. */
    suspend fun recordAndMergeStrokes(toDraw: PageToDraw) = withContext(Dispatchers.Default) {
        contentPainter.recordAndMergeStrokes(toDraw.pages.map { pageDataManager.getStrokes(it.page.pageId) to it.areaInView })
    }

    /** Records the strokes in view: a draw would run their slow pens on the main thread. */
    private suspend fun recordStrokes(toDraw: PageToDraw) = withContext(Dispatchers.Default) {
        contentPainter.recordStrokes(toDraw.pages.map {
            pageDataManager.getStrokesInRectangle(it.areaInView, it.page.pageId, byBounds = true).orEmpty() to it.areaInView
        })
    }

    /** Gets ready what the page shows from files: its background, and its images in view. */
    @MainThread
    private suspend fun prepareFiles(toDraw: PageToDraw) = coroutineScope {
        for (drawn in toDraw.pages) launch { pageBackground.prepareForEditor(drawn.page, drawn.viewport) }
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
            val images = imagesOf(toDraw) { pageDataManager.getImages(it.page.pageId) }
            contentPainter.readOtherImages(images, toDraw.viewport.zoom, toDraw.areaInView)
        }
        imageJobs = listOf(inView, others)
        return inView
    }

    private fun imagesInView(toDraw: PageToDraw): List<Image> =
        imagesOf(toDraw) { pageDataManager.getImagesInRectangle(it.areaInView, it.page.pageId).orEmpty() }

    /** The [images] of every page drawn, in the coordinates of the page that [toDraw] is at. */
    private inline fun imagesOf(toDraw: PageToDraw, images: (DrawnPage) -> List<Image>): List<Image> = toDraw.pages.flatMap {
        val offset = toDraw.viewport.scroll - it.viewport.scroll
        if (offset == Offset.Zero) images(it) else images(it).map { image -> offsetImage(image, offset) }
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
        if (lacksImages) readImages(toDraw) { CanvasEventBus.redrawPages.emit(toDraw.pages.mapTo(HashSet()) { it.page.pageId }) }
        return lacksImages
    }
}
