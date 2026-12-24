package com.ethran.notable.editor.notebook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import androidx.annotation.MainThread
import androidx.compose.ui.unit.IntSize
import androidx.core.graphics.createBitmap
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.editor.FirstPaint
import com.ethran.notable.editor.OpenPage
import com.ethran.notable.editor.PageBackground
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.editor.PageMove
import com.ethran.notable.editor.PageRequest
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.drawing.PageContent
import com.ethran.notable.editor.drawing.StrokeRecordings
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import com.ethran.notable.editor.fitZoomFor
import com.ethran.notable.utils.DomainError
import com.ethran.notable.utils.ensureNotMainThread
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds

// Previews read at a time. The pages' own loads run meanwhile.
private val reading = Dispatchers.IO.limitedParallelism(2)

// A page added to go to it is asked for within this, and is shown by that alone.
private val ASKED_FOR = 300.milliseconds

/**
 * The notebook a view shows as one vertical strip, or none while it shows a page by itself ([strip]
 * is null): what is read of its pages ([NearbyPages]), and how they are drawn ([StripRenderer]).
 *
 * @param contentOf a page's images and strokes, those of them to draw. Main thread.
 * @param zoom the view's zoom, for the width a page's background is rendered at.
 * @param viewOn what the view shows, in the coordinates of a page of the strip, or null if it isn't of it.
 * Main thread.
 * @param onPageRead a page on the screen or next to it has more to show: it was loaded, or its preview
 * was read. Main thread.
 */
internal class VerticalNotebook(
    private val context: Context,
    scope: CoroutineScope,
    private val pageDataManager: PageDataManager,
    pageLeases: PageLeases,
    private val appRepository: AppRepository,
    private val background: PageBackground,
    private val firstPaint: FirstPaint,
    contentOf: (pageId: String) -> PageContent,
    private val zoom: () -> Float,
    private val viewOn: (pageId: String) -> Rect?,
    onPageRead: (pageId: String) -> Unit,
) {
    private val log = ShipBook.getLogger("VerticalNotebook")

    // Draws the strip's strokes. Those of the pages held are recorded before they scroll into view.
    private val ink = StrokeRecordings()

    private val nearby = NearbyPages(
        scope, pageLeases,
        isLoaded = pageDataManager::validatePageDataLoaded,
        isEdited = pageDataManager::hasUnsavedContent,
        load = ::load,
        readPreview = { pageId, width, wait -> openPage(pageId)?.let { readPreview(it, width, wait) } },
        onRead = onPageRead,
        ahead = ::recordRest,
    )

    private val renderer = StripRenderer(
        context, contentOf, ink, paper = ::drawPaper, previewOf = nearby::previewOf, isReady = nearby::isReady,
    )

    private val shown = MutableStateFlow<NotebookStrip?>(null)

    /** The strip shown, or null. Written on the main thread. */
    val strip: NotebookStrip? get() = shown.value

    /**
     * The pages the strip shown should have, once those aren't its own any more: QuickNav deletes pages, a sync
     * adds and deletes them. The view has to show them then, as what is put on a page that is gone is lost.
     */
    @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
    val newPageIds: Flow<List<String>> =
        shown.flatMapLatest { it?.newPageIds(appRepository)?.debounce(ASKED_FOR) ?: emptyFlow() }

    // The view QuickNav was opened on, for its return button.
    private var returnTo: StripViewport? = null

    /** The strip to show [pageId] in, or null if it is shown by itself. Reads the database. */
    suspend fun stripFor(pageId: String): NotebookStrip? =
        if (GlobalAppSettings.current.verticalNotebooks) NotebookStrip.of(pageId, appRepository, strip) else null

    /**
     * The view, [size] large and with [fit] in force, that [request] shows [strip] in. [now] is the view
     * of the strip shown, or null if none is.
     */
    @MainThread
    fun viewFor(
        strip: NotebookStrip, request: PageRequest, now: StripViewport?, fit: FitMode, size: IntSize,
    ): StripViewport {
        // A view to keep to, if its page is still there.
        val kept = when (request.move) {
            PageMove.STAY -> now
            PageMove.RETURN -> returnTo?.takeIf { it.focus.pageId == request.pageId && IntSize(it.width, it.height) == size }
            else -> null
        }
        kept?.let { strip.layout[it.focus.pageId] }
            ?.let { return StripMoves(strip.layout, it, size).asLeft(kept.viewport) }

        val page = strip.placed(request.pageId)
        val views = StripMoves(strip.layout, page, size)
        val fitZoom = fitZoomFor(fit, page.sheet, size.width)
        return when {
            now == null -> views.opened(strip.page(page.pageId).savedScroll, fitZoom)
            request.move == PageMove.PICK || request.move == PageMove.RETURN -> views.picked(fitZoom)
            else -> views.turned(now)
        }
    }

    /**
     * The previews without which [strip] would show pages blank or blurred once it is shown as [view], which
     * is called on the main thread. To be read before it is.
     */
    suspend fun previewsFor(strip: NotebookStrip, view: () -> StripViewport): Map<String, Bitmap> {
        val (shown, unread) = withContext(Dispatchers.Main) {
            val shown = view()
            shown to shown.pagesBetween().filterNot {
                nearby.isReady(it.pageId) || !shown.isOverview && pageDataManager.isInMemory(it.pageId) ||
                    (nearby.previewOf(it.pageId)?.width ?: 0) >= shown.previewWidth(it)
            }
        }
        return readPreviews(strip, shown, unread)
    }

    /** [strip] is what the view shows from now on, with [read] from [previewsFor]. */
    @MainThread
    fun show(strip: NotebookStrip, read: Map<String, Bitmap>) {
        shown.value = strip
        nearby.put(read)
    }

    /** The view shows a page by itself from now on: every page of the strip is let go. */
    @MainThread
    fun showNone() {
        if (strip == null) return
        shown.value = null
        nearby.clear()
        ink.clear()
    }

    /** QuickNav was opened on [view] (null: a page by itself): its return button goes back there. */
    @MainThread
    fun returnTo(view: StripViewport?) {
        returnTo = view
    }

    /** Reads the pages [view] shows and those next to them, and lets the others go ([NearbyPages.show]). */
    @MainThread
    fun follow(view: StripViewport, scrolled: Boolean) {
        nearby.show(view, scrolled)
        ink.keep(nearby.pageIds)
    }

    /** Whether every page on the screen takes edits ([NearbyPages.allReady]). */
    val allReady: Boolean get() = nearby.allReady

    /** Draws [area] of the screen as [view] shows the strip: see [StripRenderer.draw]. */
    @MainThread
    fun draw(canvas: Canvas, view: StripViewport, area: Rect): DomainError? =
        renderer.draw(canvas, checkNotNull(strip), view, area)

    /**
     * What the screen shows first when [strip] comes up as [view], for a preview of that. Its pages are
     * drawn from their previews; one without, as after an edit not saved yet, from what is in memory.
     */
    suspend fun firstPicture(strip: NotebookStrip, view: StripViewport): Bitmap {
        ensureNotMainThread("VerticalNotebook.firstPicture")
        val read = readPreviews(strip, view, view.pagesBetween())
        val renderer = StripRenderer(
            context, contentOf = { PageContent(pageDataManager.getImages(it), pageDataManager.getStrokes(it)) },
            ink, paper = background::drawReady, previewOf = read::get,
            isReady = pageDataManager::isInMemory,
        )
        val picture = createBitmap(view.width, view.height)
        val canvas = Canvas(picture).apply { scale(view.viewport.zoom, view.viewport.zoom) }
        // What fails to draw is logged there. The strip itself tells the user, once it comes up.
        val _ = renderer.draw(canvas, strip, view, Rect(0, 0, view.width, view.height))
        read.values.forEach { it.recycle() }
        return picture
    }

    private fun drawPaper(canvas: Canvas, page: OpenPage, viewport: PageViewport) {
        // One that isn't held is about to show as its preview: no background is rendered for it.
        if (nearby.isHeld(page.pageId)) background.drawForEditor(canvas, page, viewport)
        else background.drawWithoutFile(canvas, page, viewport)
    }

    /** The previews there are of [pages], as wide as [view] shows them. */
    private suspend fun readPreviews(
        strip: NotebookStrip, view: StripViewport, pages: List<PlacedPage>,
    ): Map<String, Bitmap> = coroutineScope {
        val read = pages.map { page ->
            async { page.pageId to readPreview(strip.page(page.pageId), view.previewWidth(page), wait = false) }
        }.awaitAll()
        buildMap { for ((pageId, preview) in read) if (preview != null) put(pageId, preview) }
    }

    /** [FirstPaint.preview], or null if reading it failed: the page then shows as blank paper until it is loaded. */
    private suspend fun readPreview(page: OpenPage, width: Int, wait: Boolean): Bitmap? = try {
        withContext(reading) { firstPaint.preview(page, width, wait) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.e("Reading the preview of page ${page.pageId} failed", e)
        null
    }

    /** The strip's page [pageId], or null if another strip is shown by now. */
    private fun openPage(pageId: String): OpenPage? = strip?.takeIf { pageId in it }?.page(pageId)

    private suspend fun load(pageId: String) {
        val page = openPage(pageId) ?: return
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
            // What is in view of it, before the page is shown: drawing that would hold the main thread up. A
            // scroll goes on meanwhile, so until no more of the page has come into view.
            do {
                val shown = withContext(Dispatchers.Main) { viewOn(pageId) } ?: return
                val strokes = pageDataManager.getStrokesInRectangle(shown, pageId, byBounds = true).orEmpty()
            } while (ink.record(strokes, onScreen = true) > 0)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The page takes edits all the same, as one shown by itself does.
            log.e("Loading page $pageId failed", e)
        }
    }

    /** Records the rest of a page's strokes from the view outwards: a scroll comes to the nearest first. */
    private suspend fun recordRest(pageId: String) {
        val shown = withContext(Dispatchers.Main) { viewOn(pageId) } ?: return
        val middle = shown.top + shown.bottom
        ink.record(pageDataManager.getStrokes(pageId).sortedBy { abs(it.top + it.bottom - middle) }, onScreen = false)
    }

    private fun renderWidth(page: OpenPage) = backgroundRenderWidth(page.sheet, zoom())
}
