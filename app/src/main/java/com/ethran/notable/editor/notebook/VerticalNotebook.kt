package com.ethran.notable.editor.notebook

import android.graphics.Rect
import androidx.annotation.MainThread
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.editor.OpenPage
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.editor.PageMove
import com.ethran.notable.editor.PageRequest
import com.ethran.notable.editor.drawing.StrokeRecordings
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import com.ethran.notable.editor.fitZoomFor
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs

// How many pages are held and loaded at once, those nearest the middle of the view first. Zoomed far
// out more of them show; the others show as paper, and the pen stays off.
private const val MAX_HELD = 8

/**
 * The notebook a view shows as one vertical strip, or none while it shows a page by itself ([strip]
 * is null): which of its pages are held, and their loads.
 *
 * @param zoom the view's zoom, for the width a page's background is rendered at.
 * @param partInView the part of a page in the view, in page coordinates, or null. Main thread.
 * @param onPageLoaded a page on the screen or next to it was loaded. Main thread.
 */
internal class VerticalNotebook(
    scope: CoroutineScope,
    private val pageDataManager: PageDataManager,
    pageLeases: PageLeases,
    private val appRepository: AppRepository,
    private val zoom: () -> Float,
    private val partInView: (pageId: String) -> Rect?,
    onPageLoaded: (pageId: String) -> Unit,
) {
    private val log = ShipBook.getLogger("VerticalNotebook")

    /** Draws the strip's strokes. Those of the pages held are recorded before they scroll into view. */
    val ink = StrokeRecordings()

    private val inView = PagesInView(
        scope, pageLeases,
        isLoaded = pageDataManager::validatePageDataLoaded,
        load = ::load,
        onLoaded = onPageLoaded,
        ahead = { ink.record(pageDataManager.getStrokes(it), onScreen = false) },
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

    /** [strip] is what the view shows from now on, for a [move] from the view [from] of a strip or of none. */
    @MainThread
    fun show(strip: NotebookStrip, move: PageMove, from: StripView?) {
        this.strip = strip
        followed = null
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
        val onScreen = view.pagesBetween()
        val now = onScreen to view.focus
        if (now == followed) return
        val scrolled = followed != null
        followed = now
        val middle = view.centrePage.index
        val nearest = view.pagesReaching().sortedBy { abs(it.index - middle) }.take(MAX_HELD)
        val hold = (nearest + view.focus).map { it.pageId }.distinct()
        ink.keep(hold.toSet())
        inView.show(visible = onScreen.map { it.pageId }, hold = hold, scrolled = scrolled)
    }

    fun isHeld(pageId: String): Boolean = inView.isHeld(pageId)

    fun isLoading(pageId: String): Boolean = inView.isLoading(pageId)

    /** Whether every page on the screen takes edits: it is held, and its load has ended, even failed. */
    val allReady: Boolean get() = inView.allReady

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
