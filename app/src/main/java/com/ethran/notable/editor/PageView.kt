package com.ethran.notable.editor


import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import androidx.annotation.MainThread
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAndroidRect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.core.graphics.createBitmap
import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.BackgroundFrame
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.PageEdit
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.canvas.CanvasEventBus.drawingInProgress
import com.ethran.notable.editor.canvas.CanvasEventBus.waitForDrawing
import com.ethran.notable.editor.drawing.ContentPainter
import com.ethran.notable.editor.drawing.SHEET_EDGE
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import com.ethran.notable.editor.drawing.stripsAround
import com.ethran.notable.editor.notebook.NotebookStrip
import com.ethran.notable.editor.notebook.ShownPages
import com.ethran.notable.editor.notebook.StripViewport
import com.ethran.notable.editor.notebook.VerticalNotebook
import com.ethran.notable.ui.SnackConf
import com.ethran.notable.ui.SnackState
import com.ethran.notable.utils.DomainError
import com.ethran.notable.utils.checkMainThread
import com.ethran.notable.utils.ensureNotMainThread
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.system.measureTimeMillis
import kotlin.time.Duration.Companion.milliseconds

// How long a page drawn during a zoom waits for the next step to show it. Moving fingers make one about every 45 ms.
private const val NEXT_STEP_MS = 50L

/**
 * The editor's view of a page, or of a notebook's pages as one strip with one of them in focus: it decides what is
 * shown, and has it loaded, moved and drawn in the right order. [ViewportController] knows where the view is,
 * [ScreenBuffers] what is on the screen; [PagePreparer] and [PageRenderer] draw the page, which [PageDataManager] loads
 * and keeps. A strip's pages are held and drawn by [VerticalNotebook].
 *
 * Pages are read off the main thread but swapped in on it, where scroll and zoom steps run too, so
 * a step always sees the shown page together with its viewport and its screen bitmap.
 */
class PageView(
    val context: Context,
    val coroutineScope: CoroutineScope,
    val pageDataManager: PageDataManager,
    private val pageLeases: PageLeases,
    private val appRepository: AppRepository,
    val initialPageId: String,
    viewWidth: Int,
    viewHeight: Int,
    val snackManager: SnackState,
    /**
     * Called with each page this view starts showing, once it holds the page's lease: the moment the
     * page left is swapped out, before the new page takes input. It runs on the main thread under
     * the view's page lock, so it must not call back into the view.
     */
    private val onPageShown: (pageId: String) -> Unit = {},
    /**
     * Called with each page this view leaves or is disposed on, once its bitmap is on the shelf.
     * Runs like [onPageShown].
     */
    private val onPageLeft: (pageId: String) -> Unit = {},
    /**
     * Called when the view moves the focus along a notebook's strip itself, not for a [changePage], or the
     * notebook's pages changed around it ([followNotebook]): the rest of the editor has to follow. On the
     * main thread.
     */
    private val onFocusMoved: (PageRequest) -> Unit = {},
    /** The ids of the ink an open selection has lifted off its pages: they are drawn without it. Main thread. */
    private val liftedIds: () -> Set<String> = { emptySet() },
) {
    val log = ShipBook.getLogger("PageView")
    private val logCache = ShipBook.getLogger("PageViewCache")

    private var loadingJob: Job? = null
    private var recordingJob: Job? = null

    // A full redraw asked for before the shown page's data was in; its load does it. Main thread.
    private var redrawOnLoad = false

    // Counts the pages shown, so that work started for one showing is dropped once another page,
    // or the same page again, is shown. Guarded by [pageLock].
    private var showing = 0L

    val strokes: List<Stroke>
        get() = pageDataManager.getStrokes(currentPageId)

    val images: List<Image>
        get() = pageDataManager.getImages(currentPageId)

    // Until the first page is shown, the initial page without its record.
    private val openPageFlow = MutableStateFlow(OpenPage(initialPageId))

    // The page request [changePage] last made. Only the latest request is shown: one superseded
    // while a page change runs is skipped.
    private val requested = MutableStateFlow(PageRequest(0, initialPageId))

    // Requests are numbered as they are made: those below this were made to the view before this one.
    private val firstNumber = PageRequest.nextNumber()

    private val shownRequestsFlow = MutableStateFlow(0L)

    /**
     * The number of the latest page request ([changePage]) whose page this view swapped in, in the
     * same main-thread step that installs its frame; a request for the page shown counts at once.
     */
    val shownRequests: StateFlow<Long> = shownRequestsFlow.asStateFlow()

    // The lease on a page shown by itself, taken by [showPrepared]. Those of a strip's pages are with [vertical].
    private val pageLock = Any()
    private var lease: PageLease? = null // guarded by pageLock
    private var disposed = false // guarded by pageLock

    /** Current snapshot of this view's page. Read it once into a local to use several fields together. */
    val openPage: OpenPage
        get() = openPageFlow.value

    val currentPageId: String
        get() = openPage.pageId


    private val pageBackground = PageBackground(context, pageDataManager)
    private val firstPaint = FirstPaint(context, pageDataManager, pageBackground)

    /** Draws the strokes and images of the pages this view shows. What it keeps for that is freed with the view. */
    internal val contentPainter = ContentPainter(context)

    // The notebook this view shows as one vertical strip, if it does. The shown page is then the one
    // of its pages in focus, which page commands go to, and the viewport is that page's.
    private val vertical = VerticalNotebook(
        coroutineScope, pageDataManager, pageLeases, appRepository, pageBackground, firstPaint,
        contentPainter, getContent = ::contentToDraw, onPageRead = ::showLoadedPage,
    )

    // Where this view is on the page shown. [showPrepared] and [showInStrip] put it there together with the page. Scroll
    // and zoom steps move it through [commitViewport].
    private val viewportController = ViewportController(openPageFlow, vertical.strips, viewWidth, viewHeight)

    val viewWidth: Int get() = viewportController.size.width
    val viewHeight: Int get() = viewportController.size.height

    /** Whether this view is wider than tall, read from its own size rather than the device's. */
    val isLandscape: Boolean get() = viewportController.isLandscape

    val viewport: StateFlow<PageViewport> get() = viewportController.viewport

    /** Top left corner of the view, in page coordinates. */
    val scroll: Offset get() = viewport.value.scroll

    val zoom: Float get() = viewport.value.zoom

    /** The sheet of the shown page, or null for an infinite canvas. */
    val sheet: SheetSize? get() = openPage.sheet

    /**
     * What the view pans over, in the shown page's coordinates: its sheet, or the strip around it; null for an infinite
     * canvas.
     */
    val panArea: IntRect? get() = viewportController.extent.whole

    /** Where [panArea] lies on the screen now; the whole view for an infinite page. */
    val sheetArea: IntRect get() = viewportController.sheetArea

    /** Where the pen writes on the screen now: [sheetArea], or the whole view. */
    val penArea: IntRect get() = viewportController.penArea

    /** The shown page's sheet, the fit in force, and whether the view is off it, as they change. */
    val viewFit: Flow<ViewFit> get() = viewportController.viewFit

    // What is on the screen. Like the viewport it changes together with the page.
    private val screen = ScreenBuffers(viewWidth, viewHeight, viewport)

    internal val windowedBitmap: Bitmap get() = screen.bitmap
    internal val windowedCanvas: Canvas get() = screen.canvas

    /** [viewport], but during a zoom as it was before: for what needn't follow each of its steps, and would slow them down. */
    val restingViewport: StateFlow<PageViewport> =
        screen.bitmapViewports.stateIn(coroutineScope, SharingStarted.Eagerly, PageViewport())

    // Pages of the strip changed without having the focus, not yet reported to [onPageLeft].
    private val editedOtherPages = HashSet<String>()

    /** Scroll and zoom are allowed only once [pageReady]; a strip scrolls on past pages still loading. */
    val isTransformationAllowed: Boolean
        get() = openPage.isTransformationAllowed && (pageReady || vertical.strip != null)

    /** Whether the shown page's strokes and images are loaded. */
    val isPageDataLoaded: Boolean
        get() = pageDataManager.validatePageDataLoaded(currentPageId)

    /**
     * Whether the shown page's load has ended, even failed, and the page takes canvas input. In a
     * strip, whether every page on the screen has.
     */
    @Volatile
    var pageReady = false
        private set

    /** Whether [pageReady] waits for the user to zoom in, and not for a page to load. */
    val isOverview: Boolean get() = vertical.isOverview

    /** Which showing of a page is up: a new number at each page shown, the same page again too. */
    val currentShowing: Long
        get() = synchronized(pageLock) { showing }

    // Height the shown page's content needs, in page coordinates.
    private val contentHeightFlow = MutableStateFlow(SCREEN_HEIGHT)
    val contentHeight: StateFlow<Int> = contentHeightFlow.asStateFlow()


    val currentPageNumber: Int
        get() = openPage.pageNumber

    private val renderer = PageRenderer(pageDataManager, contentPainter, pageBackground)
    internal val preparer = PagePreparer(coroutineScope, pageDataManager, contentPainter, pageBackground, vertical)

    /** Whether there is newer input to show ([PagePreparer.isInputWaiting]). Main thread only. */
    var isInputWaiting by preparer::isInputWaiting

    // Held while another page is put in the view, or its strip again: one change at a time.
    private val switching = Mutex()

    init {
        coroutineScope.launch(Dispatchers.IO) {
            log.i("PageView init with initial pageId: $initialPageId")
            if (!switchToPage(PageRequest(0, initialPageId), skipIfReplaced = false)) return@launch

            launch { vertical.newPageIds.collect { switching.withLock { followNotebook(it) } } }
            requested.collect { request ->
                switching.withLock {
                    if (request.pageId != currentPageId || movesInStrip(request)) switchToPage(request)
                    else withContext(Dispatchers.Main) { markShown(request.number) }
                }
            }
        }
    }

    /**
     * Asks the view to show [newPageId]. **It doesn't notify the UI about the change.**
     *
     * Page changes run one at a time, in the order they are asked for; when several are asked for
     * while one runs, only the last of them is shown (see [switchToPage]).
     */
    fun changePage(request: PageRequest) {
        // This view asked for it when it moved the focus there ([onFocusMoved]). One from the view
        // before it, when the editor is come back to, counts as any other: its number is the last.
        if (request.move == PageMove.FOCUS && request.number <= shownRequests.value) return
        log.d("changePage requested: $currentPageId -> ${request.pageId}, request ${request.number}")
        requested.value = request
    }

    private fun markShown(number: Long) = shownRequestsFlow.update { max(it, number) }

    /**
     * Whether [request] goes somewhere even for the page in focus ([PageMove.setsView]). Not one the view
     * before this already went by: the editor is come back to where it was.
     */
    private fun movesInStrip(request: PageRequest): Boolean =
        vertical.strip != null && request.move.setsView && request.number > firstNumber

    /**
     * Shows [request]'s page in place of the page shown before, and returns false once the view is
     * disposed:
     * 1.  Off the main thread, reads the page's record and gets its bitmap for the viewport it will
     *     be shown at (see [preparePage]).
     * 2.  On the main thread, shows the page with that bitmap in one step (see [showPrepared]).
     * 3.  Loads the page's strokes and images in the background and redraws once they are in.
     *
     * A disposed view shows and loads nothing more, even if a page change was running. A page
     * prepared for a request replaced meanwhile is not shown ([skipIfReplaced]): the next one is.
     */
    @IgnorableReturnValue
    private suspend fun switchToPage(request: PageRequest, skipIfReplaced: Boolean = true): Boolean {
        val pageId = request.pageId
        log.d("changePage Entry: $currentPageId -> $pageId, request ${request.number}")
        val start = System.nanoTime()
        vertical.stripFor(pageId)?.let { return switchInStrip(it, request, skipIfReplaced) }
        val prepared = preparePage(pageId) ?: return false
        var replaced = false
        val shown = try {
            withContext(Dispatchers.Main) {
                // Checked where the page is shown, so no later request comes in between.
                replaced = skipIfReplaced && requested.value.number != request.number
                if (replaced) return@withContext null
                // Install the new page's loading job in the same main-thread task as the swap.
                showPrepared(prepared, request.number)?.also {
                    loadPage(it, redraw = !prepared.inView || prepared.shelved == null)
                }
            }
        } finally {
            // Not shown, as when the view was closed or its scope cancelled meanwhile.
            if (!prepared.inView) prepared.shelved?.let { pageDataManager.putBack(pageId, it) }
        }
        if (replaced) {
            log.d("Page $pageId not shown: request ${request.number} was replaced")
            return true
        }
        if (shown == null) return false
        log.d("New bitmap hash: ${windowedBitmap.hashCode()}, ID: $pageId")
        val from = if (prepared.shelved != null) "its bitmap on the shelf" else "its first paint"
        log.d("Page $pageId shown from $from, ${(System.nanoTime() - start) / 1_000_000} ms after the switch")
        postShownPage()
        return true
    }

    private fun postShownPage() {
        // Refresh UI without waiting for drawing.
        // TODO: Problem: Sometimes refreshUi had a problem with proper refreshing screen,
        //  using function that does not wait for drawing mostly solved the problem.
        //  but there might be still bugs with it.
        coroutineScope.launch(Dispatchers.Main) {
            // If we do it with main.immediate then it wont work.
            CanvasEventBus.refreshUiImmediately.emit(Unit)
        }
    }

    /**
     * A page read, with the bitmap to show it at [viewport], ready for [showPrepared]. A bitmap
     * taken off the shelf goes back there unless the view takes it in.
     */
    private class PreparedPage(
        val page: OpenPage,
        val viewport: PageViewport,
        val bitmap: Bitmap,
        /** The bitmap's loan from the shelf, if it came from there. */
        val shelved: PageDataManager.BorrowedBitmap?,
    ) {
        @Volatile
        var inView = false
    }

    /**
     * Reads [pageId]'s record and gets its bitmap for the viewport it will be shown at: the one on
     * [PageDataManager]'s shelf if that shows this viewport at the view's size, or else a new one
     * drawn by [FirstPaint.drawFirst]. Returns null once the view is disposed.
     *
     * The bitmap taken off the shelf is the view's until it leaves the page and [showPrepared] puts
     * it back with [PageDataManager.onExit].
     */
    private suspend fun preparePage(pageId: String): PreparedPage? {
        // Checked before the record is read: a page clean by then has its edits in the record.
        val edited = pageDataManager.hasUnsavedEdits(pageId)
        val record = pageDataManager.getPageRecord(pageId)
        if (record == null)
            snackManager.showOrUpdateSnack(SnackConf(text = "Page not found", duration = 2000))
        val page = OpenPage.load(appRepository, pageId, record)
        if (synchronized(pageLock) { disposed }) return null
        val viewport = viewportController.openingViewport(page)
        requestBackgroundFor(page, viewport)
        if (page.backgroundFilePage != null) pageDataManager.revalidateReceivedBackground(pageId)
        val shelved = pageDataManager.takeBitmapToShow(pageId, viewport, page.backgroundStyle, page.backgroundSource)
            ?.takeIf { it.bitmap.width == viewWidth && it.bitmap.height == viewHeight }
        return PreparedPage(page, viewport, shelved?.bitmap ?: newBitmap(page, viewport, edited), shelved)
    }

    /**
     * The bitmap [pageId] opens with in this view, for a preview (QuickNav): what [preparePage]
     * gets, so the page shown right after shows the same pixels ([FirstPaint.firstBitmap]). Unlike
     * [preparePage], it leaves the page's shelved bitmap where it is and shows nothing; it may
     * render a changed PDF background the page will open with. Of a notebook's strip it shows what a
     * [PageMove.PICK] goes to, the pages around included.
     */
    suspend fun firstBitmap(pageId: String): Bitmap {
        ensureNotMainThread("PageView.firstBitmap")
        vertical.stripFor(pageId)?.let { strip ->
            val view = withContext(Dispatchers.Main) { viewportFor(strip, pageId, PageMove.PICK) }
            return vertical.firstBitmap(strip, view)
        }
        val edited = pageDataManager.hasUnsavedEdits(pageId)
        val page = OpenPage.load(appRepository, pageId, pageDataManager.getPageRecord(pageId))
        return firstPaint.firstBitmap(page, viewportController.openingViewport(page), viewWidth, viewHeight, edited)
    }

    /**
     * Shows [prepared] in place of the page shown before, in one step under the page lock. It puts
     * the old page's bitmap on the shelf and keeps its viewport, takes the new page's lease and
     * closes the old one, puts in the new page with its viewport and bitmap, and reports it to
     * [onPageShown]. Returns the page, or null once the view is disposed.
     *
     * Runs on the main thread, as scroll and zoom steps do, so a step never sees one page with the
     * bitmap of another.
     */
    @MainThread
    private fun showPrepared(prepared: PreparedPage, request: Long): OpenPage? {
        checkMainThread("PageView.showPrepared")
        val page = prepared.page
        synchronized(pageLock) {
            if (disposed) return null
            val previous = lease
            if (previous != null) viewportController.leave(previous.pageId)
            leaveShown()
            lease = pageLeases.acquire(page.pageId)
            previous?.close()
            vertical.clear()

            val shown = viewportController.openingViewport(page)
            // A resize since the bitmap was drawn changed the view's size or the page's zoom. Left
            // blank then, rather than read from disk here; the redraw after loading fills it.
            val bitmap = prepared.bitmap.takeIf {
                prepared.viewport == shown && it.width == viewWidth && it.height == viewHeight &&
                    (prepared.shelved?.let { borrowed ->
                        pageDataManager.isCurrentFrame(page.pageId, borrowed.background, page.backgroundStyle)
                    } != false)
            }?.also { prepared.inView = true }
                ?: createBitmap(viewWidth, viewHeight).apply { eraseColor(Color.WHITE) }
            // A screen goes on the shelf only once it is drawn with the page's data, since a page
            // shown from the shelf isn't drawn again. A first paint gets its frame from the redraw
            // after loading.
            val background = if (prepared.inView) prepared.shelved?.background else null
            screen.show(bitmap, shown.zoom, background)
            redrawJob?.cancel()

            redrawOnLoad = false
            showing++
            pageReady = false
            openPageFlow.value = page
            viewportController.show(page.pageId, shown)
            // Under the lock, so no page is reported after [disposeOldPage] returns.
            onPageShown(page.pageId)
            // [onPageShown] may have closed the view.
            if (disposed) return null
        }
        markShown(request)
        updateContentHeight()
        return page
    }

    /**
     * Takes leave of the page shown, if there is one: its bitmap goes on the shelf, unless that
     * shows a strip. Under [pageLock]; the page's lease is still to be closed.
     */
    private fun leaveShown() {
        val shown = lease
        if (shown != null) {
            pageDataManager.onExit(shown.pageId, screen.bitmap, screen.bitmapViewport, screen.background)
            onPageLeft(shown.pageId)
        } else if (vertical.strip != null) leaveFocus()
    }

    /** Reports the strip's page in focus as left, and with it the others edited meanwhile. */
    private fun leaveFocus() {
        onPageLeft(currentPageId)
        editedOtherPages.forEach(onPageLeft)
        editedOtherPages.clear()
    }

    /** [switchToPage] for a page of [strip]: shows the strip where [viewportFor] says. */
    private suspend fun switchInStrip(strip: NotebookStrip, request: PageRequest, skipIfReplaced: Boolean): Boolean {
        val previews = vertical.previewsFor(strip) { viewportFor(strip, request.pageId, request.move) }
        val shown = withContext(Dispatchers.Main) {
            // Checked where the page is shown, so no later request comes in between.
            if (skipIfReplaced && requested.value.number != request.number) null
            else showInStrip(strip, request, previews)
        }
        if (shown == true) postShownPage()
        return shown != false
    }

    /**
     * The strip's notebook has [pageIds] now, or more of them are here: shows the strip they make, where the view
     * is, or, if the page in focus is gone, on the nearest one. The rest of the editor hears of it.
     */
    private suspend fun followNotebook(pageIds: List<String>) {
        val shown = vertical.strip ?: return
        log.d("Pages ${shown.pageIds - pageIds} are gone, ${pageIds - shown.pageIds} new, on $currentPageId")
        // Without any page left the one in focus is looked for, and not found.
        val page = shown.nearestRemaining(currentPageId, pageIds) ?: pageIds.firstOrNull() ?: currentPageId
        val strip = vertical.stripFor(page)
        // A page change may have shown them meanwhile.
        if (strip === shown) return
        if (strip == null || !withContext(Dispatchers.Main) { extendStrip(strip) }) {
            // Not skipped for a page asked for meanwhile: one that has the focus already would leave the old strip up.
            if (!switchToPage(PageRequest(shownRequests.value, page, PageMove.STAY), skipIfReplaced = false)) return
        }
        withContext(Dispatchers.Main) { onFocusMoved(PageRequest(shownRequests.value, currentPageId, PageMove.FOCUS)) }
    }

    /**
     * Puts [strip] in place of the one shown if it is that with pages added at its end. A stroke or a selection
     * under way goes on then, as no page moves. Returns whether it did.
     */
    @MainThread
    private fun extendStrip(strip: NotebookStrip): Boolean {
        checkMainThread("PageView.extendStrip")
        val shown = vertical.strip ?: return false
        if (!strip.isExtensionOf(shown)) return false
        synchronized(pageLock) {
            if (disposed) return false
            vertical.show(strip, read = emptyMap())
            openPageFlow.value = strip.page(currentPageId)
            onStripViewChanged(scrolled = false)
        }
        // The new pages show below where the strip ended, the edge of the first one just above it. A zoom's preview is
        // drawn as it settles.
        val end = viewportController.stripAt()?.screenAreaOf(shown.layout.pages.last())?.bottom ?: return true
        val top = max(0, end - SHEET_EDGE)
        if (top < viewHeight && screen.zoomPreview == null) {
            drawAreaScreenCoordinates(Rect(0, top, viewWidth, viewHeight))
            coroutineScope.launch { CanvasEventBus.refreshUi.emit(Unit) }
        }
        return true
    }

    /** Where [move] to page [pageId] takes this view on [strip]. */
    @MainThread
    private fun viewportFor(strip: NotebookStrip, pageId: String, move: PageMove): StripViewport =
        vertical.viewportFor(strip, pageId, move, viewportController.fit, viewportController.size)

    /**
     * Shows [strip] where [viewportFor] says for [request], drawn from what is in memory.
     * The pages on the screen that are not are drawn as they load, and until then from their [previews].
     * Returns false once the view is disposed.
     */
    @MainThread
    private fun showInStrip(strip: NotebookStrip, request: PageRequest, previews: Map<String, Bitmap>): Boolean {
        checkMainThread("PageView.showInStrip")
        stopReading()
        synchronized(pageLock) {
            if (disposed) return false
            val view = viewportFor(strip, request.pageId, request.move)
            val page = strip.page(view.focus.pageId)
            leaveShown()
            vertical.show(strip, previews)
            openPageFlow.value = page
            viewportController.show(page.pageId, view.roundedToPixels())
            showing++
            onStripViewChanged(scrolled = false)
            lease?.close()
            lease = null

            // As in [showPrepared], but no bitmap of a strip goes on the shelf or comes from it.
            screen.show(createBitmap(viewWidth, viewHeight), zoom, background = null)
            redrawJob?.cancel()
            // Under the lock, so no page is reported after [disposeOldPage] returns.
            onPageShown(page.pageId)
            // [onPageShown] may have closed the view.
            if (disposed) return false
        }
        markShown(request.number)
        updateContentHeight()
        drawAreaScreenCoordinates(Rect(0, 0, viewWidth, viewHeight))
        return true
    }

    /** QuickNav was opened: its return button goes back to how the view is now. */
    @MainThread
    fun onQuickNavOpened() = vertical.onQuickNavOpened()

    /**
     * Tells [vertical] where the view is, [scrolled] there or jumped, and has it read the pages that show now. It
     * has to follow every change of the viewport, the focus, the size and the strip: a page turn starts from there.
     */
    @MainThread
    private fun onStripViewChanged(scrolled: Boolean = true) {
        vertical.onViewChanged(viewportController.stripAt() ?: return, scrolled)
        pageReady = vertical.allReady
    }

    /**
     * Draws the strip's page [pageId], whose data or preview was read just now, where its ink shows, and
     * posts it. A page next to the screen shows only by ink running over onto it. Without any nothing is
     * posted, as a post turns the pen off, unless this was the last page the pen waited for.
     */
    @MainThread
    private fun showLoadedPage(pageId: String) {
        checkMainThread("PageView.showLoadedPage")
        if (vertical.strip?.contains(pageId) != true) return
        val wasReady = pageReady
        pageReady = vertical.allReady
        updateContentHeight()
        // The post that shows the page also turns the pen on, in that order. A zoom posts it, and has the pen off.
        if (drawStripPages(listOf(pageId)) || pageReady && !wasReady && screen.zoomPreview == null)
            coroutineScope.launch { CanvasEventBus.refreshUi.emit(Unit) }
    }

    /** Draws what shows of the strip's pages [pageIds] and of their ink. Returns whether it is drawn now, to be posted. */
    @MainThread
    private fun drawStripPages(pageIds: Collection<String>): Boolean {
        val view = viewportController.stripAt() ?: return false
        val shown = pageIds.mapNotNull { view.layout[it] }
            .map { view.visibleAreaOf(it, content = shownPages.screenAreaOf(pageDataManager.getContent(it.pageId))) }
            .filterNot { it.isEmpty }
        shown.forEach { drawAreaScreenCoordinates(it.toAndroidRect()) }
        return shown.isNotEmpty() && screen.zoomPreview == null
    }

    /**
     * Draws the pages [pageIds] again, whose backgrounds have come or changed; in a strip only what shows of them.
     * Returns whether there is something to post.
     */
    @MainThread
    fun redrawBackgrounds(pageIds: Set<String>): Boolean {
        checkMainThread("PageView.redrawBackgrounds")
        return if (vertical.strip == null) currentPageId in pageIds && redrawIfLoaded() else drawStripPages(pageIds)
    }

    /** Whether [pageId] is on this view: the page shown, or any page of the strip shown. */
    fun shows(pageId: String): Boolean = vertical.strip?.contains(pageId) ?: (pageId == currentPageId)

    /** Whether the view shows a notebook's pages as one strip, not a page by itself. */
    val showsStrip: Boolean get() = vertical.strip != null

    /** Which pages the view shows now, and where. */
    val shownPages: ShownPages
        get() = viewportController.stripAt()?.let { ShownPages(it) } ?: ShownPages(currentPageId, viewport.value)

    /** What undo goes through in one line of steps: the edits of the page shown, or of all pages of the strip shown. */
    val undoScope: String get() = vertical.strip?.notebookId ?: currentPageId

    /**
     * Moves the focus to [pageId], another page of [strip], which is shown: from now on page commands go to
     * it, and the viewport is that page's. Nothing on the screen moves.
     */
    private fun focusOn(strip: NotebookStrip, pageId: String) {
        synchronized(pageLock) {
            val view = viewportController.stripAt()
            if (disposed || view == null) return
            val placed = strip.placedPage(pageId)
            screen.changeFocus { checkNotNull(viewportController.stripAt(it)).viewportOf(placed) }
            leaveFocus()
            openPageFlow.value = strip.page(pageId)
            viewportController.show(pageId, view.viewportOf(placed))
            onStripViewChanged()
        }
        updateContentHeight()
        onFocusMoved(PageRequest(shownRequests.value, pageId, PageMove.FOCUS))
    }

    /**
     * Once a strip has come to rest: moves the focus to the page at the middle of the view, and
     * records where the view is. Does nothing for a page by itself.
     */
    @MainThread
    fun focusCentrePage() {
        checkMainThread("PageView.focusCentrePage")
        val strip = vertical.strip ?: return
        val centre = viewportController.stripAt()?.centrePage?.pageId ?: return
        if (centre != currentPageId) focusOn(strip, centre)
        recordPosition(currentPageId, viewport.value)
    }

    /**
     * If nothing of what [edit] changed is on the screen, scrolls the strip to where ink came, or else went, and draws
     * it anew. Returns the area of the screen to post then, which is all of it. Does nothing for a page by itself.
     */
    @MainThread
    fun scrollToEdit(edit: PageEdit): Rect? {
        checkMainThread("PageView.scrollToEdit")
        val view = viewportController.stripAt() ?: return null
        // Each by itself: one box around both would lie over a screen between them.
        val areas = listOf(edit.added, edit.removed).map(shownPages::screenAreaOf).filterNot { it.isEmpty }
        if (areas.isEmpty() || areas.any(view::shows)) return null
        // A zoom that is settling would take the view back.
        redrawJob?.cancel()
        redrawNow(currentPageId, PageViewport(scroll + view.scrollNeededFor(areas.first()) / zoom, zoom))
        focusCentrePage()
        return Rect(0, 0, viewWidth, viewHeight)
    }

    /** A new bitmap of the view's size showing [page] at [viewport] ([FirstPaint.drawFirst]). */
    private fun newBitmap(page: OpenPage, viewport: PageViewport, edited: Boolean): Bitmap =
        createBitmap(viewWidth, viewHeight).also { firstPaint.drawFirst(Canvas(it), page, viewport, edited) }

    /**
     * Puts the shown page's bitmap on the shelf for its next showing, closes its
     * lease and marks the view disposed, then stops loading the page. A disposed view shows, draws
     * and loads nothing more; [openPage] keeps the last page it showed.
     */
    fun disposeOldPage() {
        log.d("Dispose old page")
        synchronized(pageLock) {
            leaveShown()
            disposed = true
            lease?.close()
            lease = null
            vertical.clear()
        }
        cleanJob()
    }


    /**
     * Loads [page]'s strokes and images, and stops waiting for the page shown before. Once they are
     * in, it draws the page again if [redraw] or the background improved, otherwise only its margins.
     * After that it records the page's strokes, so that scrolling to them doesn't wait for slow pens.
     */
    private fun loadPage(page: OpenPage, redraw: Boolean) {
        stopReading()
        val pageId = page.pageId
        logCache.i("Init from persist layer, pageId: $pageId")
        synchronized(pageLock) {
            // Nothing would cancel a wait started after [disposeOldPage], so none starts then.
            if (disposed) return
            val loading = coroutineScope.launch(Dispatchers.IO) { awaitPageData(pageId, redraw) }
            loadingJob = loading
            // A job of its own: [resetView] waits for the load and needn't wait for this.
            recordingJob = coroutineScope.launch(Dispatchers.Main) {
                loading.join()
                preparer.recordAndMergeStrokes(pageToDraw(viewport.value))
            }
        }
    }

    /**
     * Stops what is read for the page shown, as another takes its place. Of its load only the wait:
     * [PageDataManager] decides whether that goes on.
     */
    private fun stopReading() {
        loadingJob?.cancel()
        recordingJob?.cancel()
        preparer.stopReadingImages()
    }

    private suspend fun awaitPageData(pageId: String, redraw: Boolean) {
        val ready = try {
            snackManager.showSnackDuring(text = "Loading strokes...") {
                val timeToLoad = measureTimeMillis {
                    logCache.d("Start page loading, id $pageId")
                    pageDataManager.requestPageLoadJoin(pageId)
                }
                if (!pageDataManager.validatePageDataLoaded(pageId)) {
                    // PageDataManager shows the error. The page takes input anyway, without its strokes.
                    logCache.e("Page data unavailable after load: $pageId")
                    return@showSnackDuring withContext(Dispatchers.Main) { openToInput(pageId) }
                }
                logCache.d("Strokes loaded in $timeToLoad ms")
                updateContentHeight()
                withContext(Dispatchers.Main) {
                    val shown = openPage
                    if (shown.pageId != pageId) return@withContext false
                    val toDraw = pageToDraw(viewport.value)
                    if (redraw) preparer.prepareFullDraw(toDraw) else preparer.prepareShelvedPage(toDraw)
                    finishPageLoad(shown, redraw)
                }
            }
        } catch (_: CancellationException) {
            logCache.d("Stopped waiting for page data: $pageId")
            return
        } catch (e: Exception) {
            logCache.e("Page loading failed: $pageId", e)
            withContext(Dispatchers.Main) { openToInput(pageId) }
        }
        // The post of the loaded page also turns the pen on, in that order.
        if (ready) CanvasEventBus.refreshUiImmediately.emit(Unit)
    }

    /** Draws [page] with its data, if it is still shown, and opens it to input. Returns whether it did. */
    @MainThread
    private fun finishPageLoad(page: OpenPage, redraw: Boolean): Boolean {
        checkMainThread("PageView.finishPageLoad")
        if (synchronized(pageLock) { disposed || currentPageId != page.pageId }) return false
        val background = page.backgroundFilePage?.let {
            pageDataManager.cachedBackgroundFrame(page.pageId)?.copy(style = page.backgroundStyle)
        }
        val backgroundImproved = background != null && background != screen.background
        if (redraw || redrawOnLoad || backgroundImproved) {
            if (!redrawIfLoaded()) return false
        } else {
            redrawAroundSheet()
        }
        return openToInput(page.pageId)
    }

    /** Opens [pageId] to canvas input, if it is still shown and there is such a page. Returns whether it did. */
    @MainThread
    private fun openToInput(pageId: String): Boolean {
        checkMainThread("PageView.openToInput")
        return synchronized(pageLock) {
            // What is written on a page that isn't in the database any more would be lost.
            if (disposed || currentPageId != pageId || openPage.record == null) return false
            pageReady = true
            true
        }
    }

    /** Makes [edit] on its pages, on the screen or not, without drawing it. Returns it as applied ([PageDataManager.applyEdit]). */
    @MainThread
    fun applyEdit(edit: PageEdit): PageEdit {
        checkMainThread("PageView.edit")
        val applied = pageDataManager.applyEdit(edit)
        editedOtherPages += applied.pageIds - currentPageId
        // The preview of a page of an overview is out of date now, so it is loaded.
        onStripViewChanged(scrolled = false)
        updateContentHeight()
        return applied
    }

    /** Draws the screen anew where [edit] changed it. Returns that area, to post it. */
    @IgnorableReturnValue
    @MainThread
    fun drawEdit(edit: PageEdit): Rect {
        checkMainThread("PageView.drawEdit")
        val pages = shownPages
        val from = pages.screenAreaOf(edit.removed).toAndroidRect()
        val to = pages.screenAreaOf(edit.added).toAndroidRect()
        val both = Rect(from).apply { union(to) }
        // A page whose load failed is open to the pen without its data, and shows what is written.
        if (pageReady || isDrawable) {
            // At once if the two overlap, so nothing is drawn twice.
            val areas = if (Rect.intersects(from, to)) listOf(both) else listOf(from, to)
            areas.filterNot { it.isEmpty }.forEach { drawAreaScreenCoordinates(it) }
        } else redrawOnLoad = true
        return both
    }

    // Measured and published in one step, so a measurement never overwrites a newer one.
    private fun updateContentHeight() {
        synchronized(pageLock) {
            contentHeightFlow.value = pageDataManager.contentHeight(currentPageId)
        }
    }

    private fun cleanJob() {
        pageDataManager.cancelLoadingPage(pageId = currentPageId)
        //ensure that snack is canceled, even on dispose of the page.
        stopReading()
        previewJob.cancel()
        redrawJob?.cancel()
    }


    /** What to draw of page [pageId], from any thread: its strokes and images, without those a selection has lifted off it. */
    private fun contentToDraw(pageId: String): PageContent = pageDataManager.getContent(pageId).without(liftedIds())

    fun drawAreaPageCoordinates(pageArea: Rect) = drawAreaScreenCoordinates(toScreenCoordinates(pageArea))

    /**
     * Draws [screenArea] of what is shown anew, without posting it to the screen. During a zoom another thread draws
     * and shows all of it instead ([drawPreview]).
     */
    fun drawAreaScreenCoordinates(screenArea: Rect) {
        checkMainThread("PageView.drawAreaScreenCoordinates")
        if (screen.zoomPreview != null) {
            screen.background = null // what was drawn before the zoom is out of date
            previewRequests.trySend(Unit)
            return
        }
        // A disposed view has put its bitmap on the shelf.
        val activeCanvas = synchronized(pageLock) { if (disposed) return; screen.canvas }
        val toDraw = pageToDraw(viewport.value)
        val omitsInk = toDraw.liftedIds.isNotEmpty()
        val fullDraw = screenArea.contains(0, 0, viewWidth, viewHeight)
        val frame = if (fullDraw && !omitsInk) frameForFullDraw() else null

        if (fullDraw || omitsInk) screen.background = null
        val error = if (toDraw.strip != null) vertical.draw(activeCanvas, toDraw.strip, screenArea)
        else renderer.draw(activeCanvas, screenArea, toDraw)
        if (error != null) showDrawError(error)
        if (preparer.readMissingImages(toDraw, screenArea) || error != null) screen.background = null
        else if (fullDraw) screen.background = frame
    }

    /** What is shown, to be drawn at [viewport]. */
    @MainThread
    private fun pageToDraw(viewport: PageViewport) = PageToDraw(
        openPage, viewport, viewportController.size, viewportController.stripAt(viewport),
        viewportController.writeBesideSheet, liftedIds(),
    )

    /** What a full draw of the page goes on the shelf with; null if it can't, as it lacks something. */
    private fun frameForFullDraw(): BackgroundFrame? {
        val page = openPage
        return pageDataManager.frameForFullDraw(page.pageId, page.backgroundStyle, page.backgroundFilePage != null)
    }

    private fun showDrawError(error: DomainError) {
        snackManager.showOrUpdateSnack(
            SnackConf(text = "Error during drawing page area: ${error.userMessage}", duration = 3000)
        )
    }

    /**
     * The screen around the sheet drawn again, after the screen bitmap was moved by a scroll or zoom
     * or when reopening a page from the shelf. Returns whether the view has margins. Around a strip
     * nothing is: what is there moves with the pages.
     */
    @IgnorableReturnValue
    @MainThread
    private fun redrawAroundSheet(): Boolean {
        checkMainThread("PageView.redrawAroundSheet")
        if (vertical.strip != null) return false
        val area = sheetArea
        if (viewportController.fillsView(area)) return false
        for (strip in stripsAround(area, viewWidth, viewHeight)) {
            if (!strip.isEmpty) drawAreaScreenCoordinates(strip)
        }
        return true
    }

    /**
     * Draws the whole page shown again, once its data is in, and returns whether it is drawn now, to be posted.
     * Before that it only leaves the redraw to the load: drawn without its strokes, the page would lose its first
     * paint. A strip is always drawn, with the pages that are in. During a zoom [drawPreview] draws and posts it.
     */
    @MainThread
    fun redrawIfLoaded(): Boolean {
        checkMainThread("PageView.redrawIfLoaded")
        redrawOnLoad = !isDrawable
        if (redrawOnLoad) return false
        drawAreaScreenCoordinates(Rect(0, 0, viewWidth, viewHeight))
        return screen.zoomPreview == null
    }

    /** Whether what is shown can be drawn from its data yet: a strip always, with the pages that are in. */
    internal val isDrawable: Boolean
        get() = vertical.strip != null || isPageDataLoaded

    /**
     * Moves [pageId]'s view from [start] towards [target], at the same zoom, as [commitViewport]
     * fits it: the screen is shifted and only the strips it exposes are drawn. It moves by whole
     * screen pixels, as the screen does, so the screen stays at its viewport; the rest of a step is
     * carried to the next.
     */
    private fun shiftTo(pageId: String, start: PageViewport, target: PageViewport) {
        val step = viewportController.wholePixelStep(start, target) ?: return
        // The move is cut to what the sheet allows: half a view past its edges at most.
        val next = commitViewport(pageId, step) ?: return
        // Rounded, not truncated: a whole step comes back a hair under it in floats.
        val moved = (next.scroll - start.scroll) * start.zoom
        val movement = IntOffset(moved.x.roundToInt(), moved.y.roundToInt())
        if (movement == IntOffset.Zero) return

        screen.shiftBy(movement, start.zoom, ::drawAreaScreenCoordinates)
        redrawAroundSheet()
    }


    /** Draws what the screen shows in [area] ([ScreenBuffers.drawScreen]). */
    @MainThread
    fun drawScreen(canvas: Canvas, area: Rect) = screen.drawScreen(canvas, area)

    /** Differs whenever [drawScreen] draws something else. */
    val screenKey: Any @MainThread get() = screen.key

    // Each asks for a [drawPreview]: after each step of a zoom, and when the page changes during it.
    private val previewRequests = Channel<Unit>(Channel.CONFLATED)
    private val previewJob = coroutineScope.launch(Dispatchers.Main) { for (request in previewRequests) drawPreview() }

    /**
     * Moves [pageId]'s view by a transform's [samples], if it is still shown: the steps of a
     * one-finger scroll, a two-finger drag or a pinch. Until the transform zooms, the screen is
     * shifted and only what it exposes drawn ([shiftTo]). From then on a step only moves the
     * viewport, and the screen shows the page as drawn last, scaled ([drawScreen]), while another
     * thread draws it there ([drawPreview]).
     */
    @MainThread
    suspend fun previewTransform(pageId: String, samples: List<ScreenTransform>) {
        checkMainThread("PageView.previewTransform")
        waitForDrawingWithSnack()
        val start = viewportStart(pageId) ?: return
        val target = viewportController.afterSamples(start, samples)
        if (screen.zoomPreview == null && samples.all { it.scaleFactor == 1f }) return shiftTo(pageId, start, target)
        if (target == start) return // a pinch at the end of the zoom: the screen shows this already

        val next = commitViewport(pageId, target, isDrawn = false) ?: return
        if (screen.zoomPreview == null) screen.startZoom(start)
        previewRequests.trySend(Unit)
        log.d("Transform preview: $start -> $next")
    }

    /**
     * Draws the page on another thread, where the zoom has taken it by now, for the next steps to show: so what comes
     * into view shows during the zoom. What changes on the page meanwhile asks for another draw.
     */
    private suspend fun drawPreview() {
        val preview = screen.zoomPreview ?: return
        val requested = viewport.value
        val ahead = previewViewport(requested, preview.requestedZoom)
        val drawn = viewportController.drawnAt(ahead)
        val bitmap = screen.takeSpare()
        bitmap.setHasAlpha(false) // so that the steps copy it to the screen, and don't blend it
        val wholeScreen = Rect(0, 0, bitmap.width, bitmap.height)
        val canvas = Canvas(bitmap).apply { scale(drawn.zoom, drawn.zoom) }
        val toDraw = pageToDraw(drawn)
        val error = if (toDraw.strip != null) vertical.drawOnOtherThread(canvas, toDraw.strip, wholeScreen)
        else withContext(Dispatchers.Default) { renderer.draw(canvas, wholeScreen, toDraw) }
        // The zoom has ended, or another page has come.
        if (screen.zoomPreview !== preview) return
        if (error != null) showDrawError(error)
        val next = screen.showPreview(bitmap, drawn, requested.zoom)
        // While the fingers move, their next step shows it. Shown here too, it would only hold up that step.
        val isMoving = withTimeoutOrNull(NEXT_STEP_MS.milliseconds) { viewport.first { it != requested } } != null
        // Once the fingers are lifted, [redrawAt] draws the page: images asked for here would end its reading of them.
        if (isMoving || screen.zoomPreview !== next || redrawJob?.isActive == true) return
        CanvasEventBus.refreshUiImmediately.emit(Unit)
        // The fingers rest. Scaled up from further out, the page isn't sharp yet. Once it is, its images are read too,
        // not for every zoom on the way.
        if (ahead != requested) previewRequests.trySend(Unit)
        else preparer.readMissingImages(pageToDraw(viewport.value), wholeScreen)
    }

    /**
     * Where to draw the page for a view at [requested] that had [zoomBefore] when the last draw began. On the way out
     * that is further out, where the view will be once the next draw is done: what this one doesn't reach stays white
     * until then.
     */
    private fun previewViewport(requested: PageViewport, zoomBefore: Float): PageViewport {
        if (requested.zoom >= zoomBefore) return requested
        // Squared: as far again during this draw, and once more during the next. At least a little, for a slow zoom,
        // and not so far that the page looks blurred when it is scaled up again.
        val further = (zoomBefore / requested.zoom).pow(2).coerceIn(1.1f, 1.6f)
        val middle = Offset(viewWidth / 2f, viewHeight / 2f)
        val zoomOut = ScreenTransform(scaleFactor = 1f / further, zoomPivotPx = middle)
        return viewportController.afterSamples(requested, listOf(zoomOut))
    }

    /**
     * Ends a transform of [pageId], if it is still shown: its last [samples] move the view, then a
     * zoom close to the fit's or to 100% snaps to it about [snapPivotPx] (null: no snap), and the
     * page is drawn afresh there, once. A transform that only panned, unsnapped, was drawn as it
     * went.
     */
    @MainThread
    suspend fun settleTransform(pageId: String, samples: List<ScreenTransform>, snapPivotPx: Offset?) {
        checkMainThread("PageView.settleTransform")
        waitForDrawingWithSnack()
        val start = viewportStart(pageId) ?: return
        // A transform that only panned was drawn as it went; its last pans are drawn the same way.
        if (screen.zoomPreview == null && snapPivotPx == null && samples.all { it.scaleFactor == 1f }) {
            if (samples.isNotEmpty()) previewTransform(pageId, samples)
            return
        }
        val settled = viewportController.settled(start, samples, snapPivotPx)
        log.d("Settling: $start -> $settled")
        redrawAt(pageId, settled)
    }

    /**
     * Takes [pageId], if it is still shown, to the fit in force: its zoom, back at the page's left
     * edge and keeping the vertical scroll, with the sheet framed ([framedOnArea]).
     */
    @MainThread
    suspend fun resetView(pageId: String) {
        checkMainThread("PageView.resetView")
        // Drawn before its data is in, the page would lose its first paint: the reset waits for
        // the load.
        synchronized(pageLock) { loadingJob }?.join()
        val start = viewportStart(pageId) ?: return
        redrawAt(pageId, viewportController.atFit(Offset(0f, start.scroll.y)))
        focusCentrePage()
    }

    /**
     * Puts this device's fit for the view's orientation, as saved now, in force and takes [pageId] to
     * it, if it is still shown. Read when it runs, so a choice saved for one orientation never lands
     * on a view rotated meanwhile.
     */
    @MainThread
    suspend fun refit(pageId: String) {
        checkMainThread("PageView.refit")
        viewportController.applySavedFit()
        resetView(pageId)
    }

    private var redrawJob: Job? = null

    /**
     * Moves [pageId]'s view to [target], as fitted by [commitViewport], and redraws it whole, once what
     * that needs is ready ([PagePreparer.prepareRedraw]). Until then it shows what it did before, as a zoom's preview.
     * If another page or a new size takes the screen meanwhile, this is dropped and returns
     * ([redrawJob]): what comes after it, and the pen, don't wait for a screen that is gone.
     */
    private suspend fun redrawAt(pageId: String, target: PageViewport) = coroutineScope {
        // Not the immediate dispatcher: there a cancel would run the caller at once, in the middle of the change.
        redrawJob = launch(Dispatchers.Main) {
            preparer.prepareRedraw(pageToDraw(viewportController.withinLimits(target)))
            waitForDrawingWithSnack()
            // Drawn before its data is in, a page would lose its first paint. A strip has none to lose.
            if (pageReady || vertical.strip != null) redrawNow(pageId, target)
        }
    }

    @MainThread
    private fun redrawNow(pageId: String, target: PageViewport) {
        screen.endZoom()
        val next = commitViewport(pageId, target) ?: return
        log.d("Screen dimensions: width=$SCREEN_WIDTH, height=$SCREEN_HEIGHT")
        log.d("Page View dimension: width=${viewWidth}, height=${viewHeight}")
        screen.clear(next.zoom)

        // Redraw everything at new zoom level
        val redrawRect = Rect(0, 0, screen.bitmap.width, screen.bitmap.height)

        log.d("Redrawing full logical rect: $redrawRect")
        drawAreaScreenCoordinates(redrawRect)

        log.i("Zoom and redraw completed")
    }

    /**
     * Reads the shown page's record again (after a change of its settings, such as its background)
     * and redraws the page, once its data is in. Returns whether it drew. Dropped if another page,
     * or the same page again, was shown meanwhile.
     */
    suspend fun refreshCurrentPage(): Boolean {
        val [pageId, started] = synchronized(pageLock) { currentPageId to showing }
        log.d("Refresh page: $pageId")
        val loaded = OpenPage.load(appRepository, pageId, pageDataManager.getPageRecord(pageId))
        return withContext(Dispatchers.Main) {
            if (synchronized(pageLock) { showing != started }) return@withContext false
            vertical.strip?.replace(loaded)
            val shown = openPageFlow.updateAndGet { it.withLoaded(loaded) }
            requestBackgroundFor(shown, viewport.value)
            log.i("Refreshed page $pageId, background: ${shown.backgroundName}")
            redrawIfLoaded()
        }
    }

    private fun requestBackgroundFor(page: OpenPage, viewport: PageViewport) = pageDataManager.setBackgroundRequest(
        page.pageId, page.backgroundName, page.backgroundFilePage, backgroundRenderWidth(page.sheet, viewport.zoom)
    )

    @MainThread
    fun updateDimensions(newWidth: Int, newHeight: Int) {
        checkMainThread("PageView.updateDimensions")
        if (newWidth != viewWidth || newHeight != viewHeight) {
            log.d("Updating dimensions from: $viewWidth x $viewHeight, to: $newWidth x $newHeight")

            viewportController.resize(newWidth, newHeight)
            updateCanvasDimensions()
            focusCentrePage()
        }
    }

    @MainThread
    private fun updateCanvasDimensions() {
        checkMainThread("PageView.updateCanvasDimensions")
        // The shown page goes to the new size's fit here, the pages left before when they come back.
        val _ = commitViewport(openPage.pageId, viewportController.atFit(scroll))
        screen.show(createBitmap(viewWidth, viewHeight).apply { eraseColor(Color.WHITE) }, zoom, background = null)
        redrawJob?.cancel()
        // Whoever resizes the view posts it next. A page still loading stays blank until its load draws it.
        val _ = redrawIfLoaded()
    }


    /**
     * The viewport for a scroll or zoom step begun on [pageId] to start from, or null if the view no
     * longer [shows] that page or is disposed. In a strip it is that of the page in focus, whichever
     * page the step began on.
     *
     * A step reads it once it has waited for drawing, and commits through [commitViewport] without
     * suspending again. Steps, page swaps and resizes all run on the main thread, so nothing changes
     * the viewport in between.
     */
    private fun viewportStart(pageId: String): PageViewport? =
        synchronized(pageLock) { viewport.value.takeIf { !disposed && shows(pageId) } }

    /**
     * Moves [pageId]'s view to [target], as far as its sheet allows ([ViewportController.moveTo]), and
     * records its scroll, both axes, for saving, if [pageId] is shown and has a record. Returns the
     * viewport set, which a step that reuses the screen bitmap has to move it to. Returns null,
     * changing nothing, otherwise: another page is shown, no page is shown yet, the page is missing,
     * or the view is disposed.
     *
     * In a strip it is the viewport of the page in focus, as in [viewportStart]. Its scroll is recorded once the strip
     * rests ([focusCentrePage]): on the way the page may leave the screen.
     */
    @MainThread
    private fun commitViewport(pageId: String, target: PageViewport, isDrawn: Boolean = true): PageViewport? {
        checkMainThread("PageView.commitViewport")
        val next = synchronized(pageLock) {
            if (disposed || !shows(pageId) || openPage.record == null) return null
            viewportController.moveTo(target, isDrawn)
        }
        if (vertical.strip == null) recordPosition(pageId, next) else onStripViewChanged()
        return next
    }

    /** Records [viewport]'s scroll as [pageId]'s position, to be saved, in the whole pixels the record keeps. */
    private fun recordPosition(pageId: String, viewport: PageViewport) =
        pageDataManager.recordPosition(
            pageId,
            IntOffset(viewport.scroll.x.roundToInt(), viewport.scroll.y.roundToInt()),
        )

    fun applyZoom(point: IntOffset): IntOffset {
        return point * zoom
    }

    fun removeZoom(point: IntOffset): IntOffset {
        return point / zoom
    }

    fun toScreenCoordinates(rect: Rect): Rect = viewport.value.toScreen(rect)

    suspend fun waitForDrawingWithSnack() {
        if (drawingInProgress.isLocked) {
            val _ = snackManager.runWithSnack("Waiting for drawing to finish…", resultDurationMs = 0) {
                waitForDrawing()
                "Drawing finished"
            }
        }
    }
}
