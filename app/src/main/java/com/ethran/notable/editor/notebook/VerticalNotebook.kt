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
import com.ethran.notable.editor.drawing.StrokeRecordings
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import com.ethran.notable.editor.fitZoomFor
import com.ethran.notable.utils.DomainError
import com.ethran.notable.utils.ensureNotMainThread
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs

// How many pages are held and loaded at once, those nearest the middle of the view first. Zoomed far
// out more of them show; the others show as their previews, and the pen stays off.
private const val MAX_HELD = 8

/**
 * The notebook a view shows as one vertical strip, or none while it shows a page by itself ([strip]
 * is null): which of its pages are held, their loads, and what is drawn of them.
 *
 * @param zoom the view's zoom, for the width a page's background is rendered at.
 * @param partInView the part of a page in the view, in page coordinates, or null. Main thread.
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
    firstPaint: FirstPaint,
    private val zoom: () -> Float,
    private val partInView: (pageId: String) -> Rect?,
    private val onPageRead: (pageId: String) -> Unit,
) {
    private val log = ShipBook.getLogger("VerticalNotebook")

    // Draws the strip's strokes. Those of the pages held are recorded before they scroll into view.
    private val ink = StrokeRecordings()

    private val previews = PagePreviews(
        scope, read = firstPaint::preview, onRead = { if (previewOf(it) != null) onPageRead(it) },
    )

    private val inView = PagesInView(
        scope, pageLeases,
        isLoaded = pageDataManager::validatePageDataLoaded,
        load = ::load,
        onLoaded = {
            previews.drop(it)
            onPageRead(it)
        },
        ahead = { ink.record(pageDataManager.getStrokes(it), onScreen = false) },
    )

    private val renderer = StripRenderer(
        context, pageDataManager, ink, paper = ::drawPaper, previewOf = ::previewOf, isLoading = inView::isLoading,
    )

    /** The strip shown, or null. Written on the main thread. */
    @Volatile
    var strip: NotebookStrip? = null
        private set

    // The pages [follow] last found on the screen, and the one in focus; null after a [show].
    private var followed: Pair<List<PlacedPage>, PlacedPage>? = null

    // The view a page was first picked from in QuickNav, to return to. Null once the user moved the view.
    private var pickedFrom: StripView? = null

    /** The strip to show [pageId] in, or null if it is shown by itself. Reads the database. */
    suspend fun stripFor(pageId: String): NotebookStrip? =
        if (GlobalAppSettings.current.verticalNotebooks) NotebookStrip.of(pageId, appRepository, strip) else null

    /**
     * The view, [size] large and with [fit] in force, that [request] shows [strip] in. [now] is the view
     * of the strip shown, or null if none is.
     */
    @MainThread
    fun viewFor(strip: NotebookStrip, request: PageRequest, now: StripView?, fit: FitMode, size: IntSize): StripView {
        val page = strip.placed(request.pageId)
        val views = StripViews(strip.layout, page, size)
        val fitZoom = fitZoomFor(fit, page.sheet, size.width)
        if (now == null) return views.opened(strip.page(page.pageId).savedScroll, fitZoom)
        return when (request.move) {
            PageMove.TURN, PageMove.FOCUS -> views.turned(now)
            PageMove.PICK -> views.picked(now, fitZoom)
            // Asked for with no other page picked, the view stays.
            PageMove.RETURN -> listOfNotNull(pickedFrom, now)
                .firstOrNull { it.focus.pageId == page.pageId && IntSize(it.width, it.height) == size }
                ?.let { views.asLeft(it.viewport) } ?: views.picked(now, fitZoom)
        }
    }

    /**
     * The previews without which [strip] would show blank pages once it is shown as [view], which is
     * called on the main thread. To be read before it is.
     */
    suspend fun previewsFor(strip: NotebookStrip, view: () -> StripView): Map<String, Bitmap> {
        val unread = withContext(Dispatchers.Main) {
            val shown = view()
            shown.pagesBetween().filter { !pageDataManager.isInMemory(it.pageId) && previews[it.pageId] == null }
                .map { UnreadPage(strip.page(it.pageId), shown.onScreen(it).width, alone = false) }
        }
        return previews.readNow(unread)
    }

    /**
     * [strip] is what the view shows from now on, for a [move] from the view [from] of a strip or of
     * none, with [read] from [previewsFor].
     */
    @MainThread
    fun show(strip: NotebookStrip, move: PageMove, from: StripView?, read: Map<String, Bitmap>) {
        this.strip = strip
        followed = null
        previews.put(read)
        pickedFrom = if (move == PageMove.PICK) pickedFrom ?: from else null
    }

    /** The view shows a page by itself from now on: every page of the strip is let go. */
    @MainThread
    fun showNone() {
        if (strip == null) return
        strip = null
        followed = null
        pickedFrom = null
        inView.clear()
        previews.show(emptyList(), scrolled = false)
        ink.clear()
    }

    /** The user moved the view. */
    @MainThread
    fun moved() {
        pickedFrom = null
    }

    /**
     * Holds and loads the pages [view] shows and those next to them, whose ink may run over onto
     * them, and lets the others go. The page in focus is held wherever the view goes: a selection
     * keeps the focus on its page, and is put down there.
     */
    @MainThread
    fun follow(view: StripView) {
        val strip = strip ?: return
        val onScreen = view.pagesBetween()
        val now = onScreen to view.focus
        if (now == followed) return
        val scrolled = followed != null
        followed = now
        val middle = view.centrePage.index
        val near = view.pagesReaching()
        val nearest = near.sortedBy { abs(it.index - middle) }.take(MAX_HELD)
        val hold = (nearest + view.focus).map { it.pageId }.distinct()
        ink.keep(hold.toSet())
        inView.show(visible = onScreen.map { it.pageId }, hold = hold, scrolled = scrolled)
        // Those on the screen first.
        val unread = (onScreen + near).distinct()
            .filter { if (inView.isHeld(it.pageId)) inView.isLoading(it.pageId) else it in onScreen }
            .map { UnreadPage(strip.page(it.pageId), view.onScreen(it).width, alone = !inView.isHeld(it.pageId)) }
        previews.show(unread, scrolled)
    }

    /** Whether every page on the screen takes edits: it is held, and its load has ended, even failed. */
    val allReady: Boolean get() = inView.allReady

    /** Draws [area] of the screen as [view] shows the strip: see [StripRenderer.draw]. */
    @MainThread
    fun draw(
        canvas: Canvas, view: StripView, area: Rect, ignoredStrokeIds: List<String>, ignoredImageIds: List<String>,
    ): DomainError? = renderer.draw(canvas, checkNotNull(strip), view, area, ignoredStrokeIds, ignoredImageIds)

    /**
     * What the screen shows first when [strip] comes up as [view], for a preview of that. Its pages are
     * drawn from their previews; one without, as after an edit not saved yet, from what is in memory.
     */
    suspend fun firstPicture(strip: NotebookStrip, view: StripView): Bitmap {
        ensureNotMainThread("VerticalNotebook.firstPicture")
        val pages = view.pagesBetween().map { UnreadPage(strip.page(it.pageId), view.onScreen(it).width, alone = false) }
        val read = previews.readNow(pages)
        val renderer = StripRenderer(
            context, pageDataManager, ink, paper = background::drawReady, previewOf = read::get,
            isLoading = { !pageDataManager.isInMemory(it) },
        )
        val picture = createBitmap(view.width, view.height)
        val canvas = Canvas(picture).apply { scale(view.viewport.zoom, view.viewport.zoom) }
        renderer.draw(canvas, strip, view, Rect(0, 0, view.width, view.height), emptyList(), emptyList())
        read.values.forEach { it.recycle() }
        return picture
    }

    /**
     * What stands in for [pageId]: its preview, unless it is held and ready. One that isn't held may be in
     * memory, but without its background file ([drawPaper]), which the preview shows.
     */
    private fun previewOf(pageId: String): Bitmap? =
        if (inView.isHeld(pageId) && !inView.isLoading(pageId)) null else previews[pageId]

    private fun drawPaper(canvas: Canvas, page: OpenPage, viewport: PageViewport) {
        // One that isn't held is only passing by, or far from the middle: no background is rendered for it.
        if (inView.isHeld(page.pageId)) background.drawForEditor(canvas, page, viewport)
        else background.drawWithoutFile(canvas, page, viewport)
    }

    private suspend fun load(pageId: String) {
        val page = strip?.takeIf { pageId in it }?.page(pageId) ?: return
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
            // Of what is in view, before the page is shown: that then holds the main thread up less.
            val shown = withContext(Dispatchers.Main) { partInView(pageId) } ?: return
            val strokes = pageDataManager.getStrokesInRectangle(shown, pageId, byBounds = true).orEmpty()
            ink.record(strokes, onScreen = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The page takes edits all the same, as one shown by itself does.
            log.e("Loading page $pageId failed", e)
        }
    }

    private fun renderWidth(page: OpenPage) = backgroundRenderWidth(page.sheet, zoom())
}
