package com.ethran.notable.editor.notebook

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import androidx.annotation.MainThread
import androidx.compose.ui.unit.IntSize
import androidx.core.graphics.createBitmap
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.Ink
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.editor.FirstPaint
import com.ethran.notable.editor.OpenPage
import com.ethran.notable.editor.PageBackground
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.editor.PageMove
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.drawing.InkPainter
import com.ethran.notable.utils.DomainError
import com.ethran.notable.utils.ensureNotMainThread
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

// A page added to go to it is asked for within this, and is shown by that alone.
private val ASKED_FOR = 300.milliseconds

/**
 * The notebook a view shows as one vertical strip, and where the view is on it, or none while it shows a page by
 * itself ([strip] is null). It ties together what is read of the pages ([NearbyPages], [StripPageReader]), how they
 * are drawn ([StripRenderer]) and where a request for one goes ([StripMoves]).
 *
 * @param inkPainter draws the view's ink. That of the pages held is prepared before they scroll into view.
 * @param inkOf a page's ink, what of it is to be drawn. Main thread.
 * @param onPageRead a page on the screen or next to it has more to show: it was loaded, or its preview
 * was read. Main thread.
 */
internal class VerticalNotebook(
    scope: CoroutineScope,
    private val pageDataManager: PageDataManager,
    pageLeases: PageLeases,
    private val appRepository: AppRepository,
    private val background: PageBackground,
    firstPaint: FirstPaint,
    private val inkPainter: InkPainter,
    inkOf: (pageId: String) -> Ink,
    onPageRead: (pageId: String) -> Unit,
) {
    private val shown = MutableStateFlow<NotebookStrip?>(null)

    /** The strip shown, or null. Written on the main thread. */
    val strip: NotebookStrip? get() = shown.value

    // Where the view is on it. Written on the main thread, and read by the pages' loads.
    @Volatile
    private var viewport: StripViewport? = null

    // Where it was when QuickNav was opened, for its return button.
    private var beforeQuickNav: StripViewport? = null

    private val reader = StripPageReader(
        pageDataManager, firstPaint, inkPainter,
        pageOf = { pageId -> strip?.takeIf { pageId in it }?.page(pageId) }, viewport = { viewport },
    )

    private val nearby = NearbyPages(scope, pageLeases, reader, onRead = onPageRead)

    private val renderer = StripRenderer(
        inkOf, inkPainter, paper = ::drawPaper, previewOf = nearby::previewOf, isReady = nearby::isReady,
    )

    /**
     * The pages the strip shown should have, once those aren't its own any more: QuickNav deletes pages, a sync
     * adds and deletes them. The view has to show them then, as what is put on a page that is gone is lost.
     */
    @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
    val newPageIds: Flow<List<String>> =
        shown.flatMapLatest { it?.newPageIds(appRepository)?.debounce(ASKED_FOR) ?: emptyFlow() }

    /** The strip to show [pageId] in, or null if it is shown by itself. Reads the database. */
    suspend fun stripFor(pageId: String): NotebookStrip? =
        if (GlobalAppSettings.current.verticalNotebooks) NotebookStrip.of(pageId, appRepository, strip) else null

    /** [strip] as [move] to its page [pageId] shows it, in a view of [size] with [fit] in force ([StripMoves]). */
    @MainThread
    fun viewportFor(strip: NotebookStrip, pageId: String, move: PageMove, fit: FitMode, size: IntSize): StripViewport =
        StripMoves(strip, fit, size).to(pageId, move, now = viewport, before = beforeQuickNav)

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
        viewport = null
        nearby.clear()
    }

    /** QuickNav was opened: its return button goes back to where the view is now. */
    @MainThread
    fun onQuickNavOpened() {
        beforeQuickNav = viewport
    }

    /**
     * The view is at [view] now: reads the pages it shows and those next to them, and lets the others go
     * ([NearbyPages.show]).
     */
    @MainThread
    fun follow(view: StripViewport, scrolled: Boolean) {
        viewport = view
        nearby.show(view, scrolled)
    }

    /** The pages whose ink is drawn from their data, on the screen or next to it, as [view] shows them. */
    @MainThread
    fun drawnPages(view: StripViewport): List<ShownPage> = ShownPages(view).let { pages -> nearby.readyPageIds.mapNotNull { pages[it] } }

    /** Renders the backgrounds of the pages that [view] shows, if they aren't there yet, and waits for them. */
    @MainThread
    suspend fun prepareBackgrounds(view: StripViewport): Unit = coroutineScope {
        val strip = strip ?: return@coroutineScope
        for (page in view.pagesBetween()) if (nearby.isReady(page.pageId))
            launch { background.prepareForEditor(strip.page(page.pageId), view.viewportOf(page)) }
    }

    /** Whether every page on the screen takes edits ([NearbyPages.allReady]). */
    val allReady: Boolean get() = viewport?.let(nearby::allReady) == true

    /** Whether the strip is zoomed out too far to be edited ([StripViewport.isOverview]). */
    val isOverview: Boolean get() = viewport?.isOverview == true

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
        reader.readImages(view, view.pagesReaching().map { it.pageId }.filter { it !in read && pageDataManager.isInMemory(it) })
        val renderer = StripRenderer(
            inkOf = pageDataManager::inkOf, inkPainter, paper = background::drawReady,
            previewOf = read::get, isReady = pageDataManager::isInMemory,
        )
        val picture = createBitmap(view.width, view.height)
        val canvas = Canvas(picture).apply { scale(view.viewport.zoom, view.viewport.zoom) }
        // What fails to draw is logged there. The strip itself tells the user, once it comes up.
        val _ = renderer.draw(canvas, strip, view, Rect(0, 0, view.width, view.height))
        read.values.forEach { it.recycle() }
        return picture
    }

    private fun drawPaper(canvas: Canvas, page: OpenPage, viewport: PageViewport) {
        // One that isn't held is about to show as its preview: no background is rendered for it. Nor from here for one
        // still loading: its load does that, and has the page drawn at its end.
        if (nearby.isHeld(page.pageId)) background.drawForEditor(canvas, page, viewport, render = nearby.isReady(page.pageId))
        else background.drawWithoutFile(canvas, page, viewport)
    }

    /** The previews there are of [pages], as wide as [view] shows them. */
    private suspend fun readPreviews(
        strip: NotebookStrip, view: StripViewport, pages: List<PlacedPage>,
    ): Map<String, Bitmap> = coroutineScope {
        val read = pages.map { page ->
            async { page.pageId to reader.readPreview(strip.page(page.pageId), view.previewWidth(page), wait = false) }
        }.awaitAll()
        buildMap { for ((pageId, preview) in read) if (preview != null) put(pageId, preview) }
    }
}
