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
import androidx.compose.ui.unit.IntSize
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withScale
import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.BackgroundFrame
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.canvas.CanvasEventBus.drawingInProgress
import com.ethran.notable.editor.canvas.CanvasEventBus.waitForDrawing
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import com.ethran.notable.editor.drawing.drawStrips
import com.ethran.notable.editor.drawing.stripsAround
import com.ethran.notable.editor.drawing.drawOnCanvasFromPage
import com.ethran.notable.editor.notebook.NotebookStrip
import com.ethran.notable.editor.notebook.PlacedPage
import com.ethran.notable.editor.notebook.StripView
import com.ethran.notable.editor.notebook.UnreadPage
import com.ethran.notable.editor.notebook.VerticalNotebook
import com.ethran.notable.editor.utils.divideStrokesFromCut
import com.ethran.notable.editor.utils.minus
import com.ethran.notable.editor.utils.strokeBounds
import com.ethran.notable.ui.SnackConf
import com.ethran.notable.ui.SnackState
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.DomainError
import com.ethran.notable.utils.checkMainThread
import com.ethran.notable.utils.ensureNotMainThread
import com.ethran.notable.utils.onError
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.system.measureTimeMillis

const val OVERLAP = 2

// Two zooms within this of each other are the same zoom: a fitted zoom is a division.
private const val ZOOM_APPROX_EPSILON = 0.01f

// How far, in page pixels, a view may be from framing its sheet and still count as framed.
private const val FRAMED_SLACK_PX = 0.5f

/** What the toolbar shows of a [PageView]: the shown page's [sheet], the [fit] in force, and whether the view [isOffFit]. */
data class ViewFit(val sheet: SheetSize?, val fit: FitMode, val isOffFit: Boolean)

data class PageCutMoveResult(
    val previousStrokes: List<Stroke>,
    val movedStrokes: List<Stroke>,
)

/**
 * Manages the state and rendering of a single page within the editor.
 * It delegates task to PageDataManager, which is responsible for loading data from db,
 * and caching it.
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
    var viewWidth: Int,
    var viewHeight: Int,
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
     * Called when the view moves the focus along a notebook's strip itself ([focusOn]), not for a
     * [changePage]: the rest of the editor has to follow. On the main thread, after [onPageShown].
     */
    private val onFocusMoved: (PageRequest) -> Unit = {},
) {
    // TODO: unify width height variable

    val log = ShipBook.getLogger("PageView")
    private val logCache = ShipBook.getLogger("PageViewCache")

    private var loadingJob: Job? = null

    @Volatile
    private var windowedBackground: BackgroundFrame? = null

    // A full redraw asked for before the shown page's data was in; its load does it. Main thread.
    private var redrawOnLoad = false

    // Counts the pages shown, so that work started for one showing is dropped once another page,
    // or the same page again, is shown. Guarded by [pageLock].
    private var showing = 0L

    @Volatile
    var windowedBitmap = createBitmap(viewWidth, viewHeight)
        private set

    @Volatile
    var windowedCanvas = Canvas(windowedBitmap)
        private set

    // Spare screen-sized buffer reused by scrolls and transform previews to avoid
    // allocating a new bitmap on every step. Ping-ponged with windowedBitmap; recreated
    // when its size or config no longer matches, and dropped on a page switch.
    private var viewportBackBuffer: Bitmap? = null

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

    // The lease on the shown page, taken by [showPrepared] and dropped by [disposeOldPage].
    private val pageLock = Any()
    private var lease: PageLease? = null // guarded by pageLock
    private var disposed = false // guarded by pageLock

    /** Current snapshot of this view's page. Read it once into a local to use several fields together. */
    val openPage: OpenPage
        get() = openPageFlow.value

    val currentPageId: String
        get() = openPage.pageId


    // The shown page's viewport. [showPrepared] replaces it together with the page. Scroll and zoom
    // steps change it through [commitViewport]. A resize resets its zoom.
    private val viewportFlow = MutableStateFlow(PageViewport())
    val viewport: StateFlow<PageViewport> = viewportFlow.asStateFlow()

    /**
     * What the view moves over, in the shown page's coordinates (null: an infinite canvas): [whole]
     * is what panning and the pen are kept to, [framed] what a fit frames. Both are the page's
     * [sheet], or in a notebook's strip the whole strip, framed at the page's width.
     */
    private data class Extent(val sheet: SheetSize?, val whole: IntRect?, val framed: IntRect?)

    // The shown page's extent, set with the page by [showPrepared] and [showInStrip].
    private val extentFlow = MutableStateFlow(Extent(null, null, null))

    // The view's size, set with [viewWidth] and [viewHeight] by [updateDimensions]: what the sheet's
    // place and the fit depend on besides the page and the viewport.
    private val viewSizeFlow = MutableStateFlow(IntSize(viewWidth, viewHeight))

    /**
     * Where the pen writes on the screen ([penArea]), each time it moves: with the viewport, or
     * with the page shown, which may be at an equal viewport. To be collected on the main thread.
     */
    val penAreas: Flow<List<IntRect>> =
        combine(extentFlow, viewportFlow, viewSizeFlow) { _, _, _ -> penArea(writes = true) }.distinctUntilChanged()

    // The fit in force: this device's setting for the view's orientation. It follows the view, not
    // the page, so it is set when the view is made, resized, or given another fit ([refit]).
    private val fitFlow = MutableStateFlow(deviceFit())

    /** The shown page's sheet, the fit in force, and whether the view is off it, as they change. */
    val viewFit: Flow<ViewFit> =
        combine(extentFlow, fitFlow, viewportFlow, viewSizeFlow) { extent, fit, viewport, size ->
            ViewFit(extent.sheet, fit, isOffFit = isOffFit(viewport, extent, fit, size))
        }.distinctUntilChanged()

    /**
     * Whether [viewport] is away from where [fit] puts a page with [extent] in a view of [size]: at
     * another zoom, or, panned, no longer framing the sheet ([framedOnArea]).
     */
    private fun isOffFit(viewport: PageViewport, extent: Extent, fit: FitMode, size: IntSize): Boolean {
        val framed = framedOnArea(viewport, extent.framed, size.width, size.height).scroll
        return abs(viewport.zoom - fitZoomFor(fit, extent.sheet, size.width)) > ZOOM_APPROX_EPSILON ||
            (viewport.scroll - framed).getDistance() > FRAMED_SLACK_PX
    }

    // Top left corner of the view, in page coordinates.
    val scroll: Offset
        get() = viewportFlow.value.scroll

    val zoom: Float
        get() = viewportFlow.value.zoom

    // Pages this view has shown and left, with the viewport they had. Guarded by pageLock.
    private val leftPages = HashMap<String, LeftViewport>()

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

    /** Which showing of a page is up: a new number at each page shown, the same page again too. */
    val currentShowing: Long
        get() = synchronized(pageLock) { showing }

    // Height the shown page's content needs, in page coordinates.
    private val contentHeightFlow = MutableStateFlow(SCREEN_HEIGHT)
    val contentHeight: StateFlow<Int> = contentHeightFlow.asStateFlow()


    val currentPageNumber: Int
        get() = openPage.pageNumber

    private val pageBackground = PageBackground(context, pageDataManager)
    private val firstPaint = FirstPaint(context, pageDataManager, pageBackground)

    // The notebook this view shows as one vertical strip, if it does. The shown page is then the one
    // of its pages in focus, which edits and page commands go to, and the viewport is that page's.
    private val vertical = VerticalNotebook(
        context, coroutineScope, pageDataManager, pageLeases, appRepository, pageBackground, firstPaint,
        zoom = { viewportFlow.value.zoom }, partInView = ::partInView, onPageRead = ::showReadInStrip,
    )

    init {
        coroutineScope.launch(Dispatchers.IO) {
            log.i("PageView init with initial pageId: $initialPageId")
            if (!switchToPage(PageRequest(0, initialPageId), skipIfReplaced = false)) return@launch

            requested.collect { request ->
                if (request.pageId != currentPageId || movesInStrip(request)) switchToPage(request)
                else withContext(Dispatchers.Main) { markShown(request.number) }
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
     * Whether [request] goes somewhere even for the page in focus, which may show anywhere in a strip, or
     * hardly at all. Not one the view before this already went by: the editor is come back to where it was.
     */
    private fun movesInStrip(request: PageRequest): Boolean = vertical.strip != null && request.number > firstNumber &&
        (request.move == PageMove.PICK || request.move == PageMove.RETURN)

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
        val viewport = viewportToShow(page)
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
            val view = withContext(Dispatchers.Main) { viewFor(strip, PageRequest(0, pageId, PageMove.PICK)) }
            return vertical.firstPicture(strip, view)
        }
        val edited = pageDataManager.hasUnsavedEdits(pageId)
        val page = OpenPage.load(appRepository, pageId, pageDataManager.getPageRecord(pageId))
        return firstPaint.firstBitmap(page, viewportToShow(page), viewWidth, viewHeight, edited)
    }

    private fun viewportToShow(page: OpenPage): PageViewport = openingViewport(
        left = synchronized(pageLock) { leftPages[page.pageId] },
        saved = page.savedScroll,
        zoom = fitZoomFor(fitFlow.value, page.sheet, viewWidth),
        sheet = page.sheet,
        viewWidth = viewWidth,
        viewHeight = viewHeight,
    )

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
            if (previous != null)
                leftPages[previous.pageId] = LeftViewport(viewportFlow.value, viewWidth, viewHeight)
            leaveShown()
            lease = pageLeases.acquire(page.pageId)
            previous?.close()
            vertical.showNone()

            val shown = viewportToShow(page)
            leftPages.remove(page.pageId)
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
            windowedBackground = if (prepared.inView) prepared.shelved?.background else null
            windowedBitmap = bitmap
            windowedCanvas = Canvas(bitmap).apply { scale(shown.zoom, shown.zoom) }
            // The spare buffer and a transform's preview belong to the page left.
            viewportBackBuffer = null
            transformPreview = null

            redrawOnLoad = false
            showing++
            pageReady = false
            openPageFlow.value = page
            extentFlow.value = Extent(page.sheet, whole = page.sheet?.area, framed = page.sheet?.area)
            viewportFlow.value = shown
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
            val (bitmap, drawnAt) = renderedScreen()
            pageDataManager.onExit(shown.pageId, bitmap, drawnAt, renderedBackground())
            onPageLeft(shown.pageId)
        } else if (vertical.strip != null) onPageLeft(currentPageId)
    }

    /** [switchToPage] for a page of [strip]: shows the strip with the page in focus. */
    private suspend fun switchInStrip(strip: NotebookStrip, request: PageRequest, skipIfReplaced: Boolean): Boolean {
        val previews = vertical.previewsFor(strip) { viewFor(strip, request) }
        val shown = withContext(Dispatchers.Main) {
            // Checked where the page is shown, so no later request comes in between.
            if (skipIfReplaced && requested.value.number != request.number) null
            else showInStrip(strip, request, previews)
        }
        if (shown == true) postShownPage()
        return shown != false
    }

    /** The view [request] shows [strip] in, from where this one is now. */
    @MainThread
    private fun viewFor(strip: NotebookStrip, request: PageRequest): StripView =
        vertical.viewFor(strip, request, now = stripView(), fitFlow.value, viewSizeFlow.value)

    /**
     * Shows [strip] with [request]'s page in focus, where [viewFor] says, drawn from what is in memory.
     * The pages on the screen that are not are drawn as they load, and until then from their [previews].
     * Returns false once the view is disposed.
     */
    @MainThread
    private fun showInStrip(strip: NotebookStrip, request: PageRequest, previews: Map<UnreadPage, Bitmap>): Boolean {
        checkMainThread("PageView.showInStrip")
        val page = strip.page(request.pageId)
        loadingJob?.cancel()
        synchronized(pageLock) {
            if (disposed) return false
            val from = stripView()
            val view = viewFor(strip, request)
            leaveShown()
            vertical.show(strip, request.move, from, previews)
            openPageFlow.value = page
            extentFlow.value = extentIn(strip, page)
            viewportFlow.value = view.onWholePixels()
            showing++
            followStrip()
            lease?.close()
            lease = null

            // As in [showPrepared], but no bitmap of a strip goes on the shelf or comes from it.
            windowedBackground = null
            windowedBitmap = createBitmap(viewWidth, viewHeight)
            windowedCanvas = Canvas(windowedBitmap).apply { scale(zoom, zoom) }
            viewportBackBuffer = null
            transformPreview = null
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

    private fun extentIn(strip: NotebookStrip, page: OpenPage) =
        Extent(page.sheet, whole = strip.areaFrom(page.pageId), framed = strip.frameFrom(page.pageId))

    /** QuickNav was opened: its return button goes back to how the view is now. */
    @MainThread
    fun onQuickNavOpened() = vertical.forgetPickedFrom()

    /** The strip as the view shows it at [viewport], or null for a page by itself. */
    private fun stripView(viewport: PageViewport = viewportFlow.value): StripView? = vertical.strip?.let {
        StripView(it.layout, it.placed(currentPageId), viewport, viewWidth, viewHeight)
    }

    /** Holds and loads the strip's pages that show now. */
    @MainThread
    private fun followStrip() {
        vertical.follow(stripView() ?: return)
        pageReady = vertical.allReady
    }

    /**
     * Draws the strip's page [pageId], whose data or preview was read just now, where its ink shows, and
     * posts it. A page next to the screen shows only by ink running over onto it. Without any nothing is
     * posted, as a post turns the pen off, unless this was the last page the pen waited for.
     */
    @MainThread
    private fun showReadInStrip(pageId: String) {
        checkMainThread("PageView.showReadInStrip")
        val view = stripView() ?: return
        val page = view.layout[pageId] ?: return
        val wasReady = pageReady
        pageReady = vertical.allReady
        updateContentHeight()
        // A zoom's preview is no rendered screen; the settle draws the page.
        if (transformPreview != null) return
        val shown = view.inkInView(page, writeBesideSheet).toAndroidRect()
        val shows = !shown.isEmpty &&
            (page in view.pagesBetween() || hasStrokes(view, page, shown) || hasImages(view, page, shown))
        if (shows) drawAreaScreenCoordinates(shown)
        // The post that shows the page also turns the pen on, in that order.
        if (shows || pageReady && !wasReady) coroutineScope.launch { CanvasEventBus.refreshUi.emit(Unit) }
    }

    /** The part of the strip's page [pageId] whose ink is in the view, in that page's coordinates, or null. */
    private fun partInView(pageId: String): Rect? {
        val view = stripView() ?: return null
        val page = view.layout[pageId] ?: return null
        val shown = view.inkInView(page, writeBesideSheet)
        return if (shown.isEmpty) null else view.viewportOf(page).toPage(shown.toAndroidRect())
    }

    /** Whether [page] has strokes on [area] of the screen, by their bounds. */
    private fun hasStrokes(view: StripView, page: PlacedPage, area: Rect): Boolean =
        !pageDataManager.getStrokesInRectangle(view.viewportOf(page).toPage(area), page.pageId, byBounds = true)
            .isNullOrEmpty()

    private fun hasImages(view: StripView, page: PlacedPage, area: Rect): Boolean =
        !pageDataManager.getImagesInRectangle(view.viewportOf(page).toPage(area), page.pageId).isNullOrEmpty()

    /** Whether [pageId] is on this view: the page shown, or any page of the strip shown. */
    fun shows(pageId: String): Boolean = vertical.strip?.contains(pageId) ?: (pageId == currentPageId)

    /** The page the screen point [at] belongs to: in a strip the one under it, or the nearest. */
    fun pageAt(at: Offset): String = stripView()?.pageAt(at.y)?.pageId ?: currentPageId

    /**
     * The pages an edit across [area] of the screen may have to change: the strip's pages with
     * strokes showing there, and last the page in focus.
     */
    fun pagesInked(area: Rect): List<String> {
        val view = stripView() ?: return listOf(currentPageId)
        val others = view.pagesReaching(area.top, area.bottom).filter { page ->
            val shown = view.inkArea(page, writeBesideSheet).toAndroidRect()
            page != view.focus && shown.intersect(area) && hasStrokes(view, page, shown)
        }
        return others.map { it.pageId } + currentPageId
    }

    /** Whether the view shows a notebook's pages as one strip, not a page by itself. */
    val showsStrip: Boolean get() = vertical.strip != null

    /**
     * How far down content of the page in focus put at [zone] of it has to move to show. In a strip
     * a page's ink shows on its sheet, or, written beside too, over the pages next to it.
     */
    fun shiftToShow(zone: Rect): Int {
        val strip = vertical.strip ?: return 0
        val page = strip.placed(currentPageId)
        return strip.layout.shiftIntoSpan(page, page.top + zone.top, page.top + zone.bottom, writeBesideSheet)
    }

    /**
     * Moves the focus to [pageId], another page of the strip shown: from now on edits and page
     * commands go to it, and the viewport is that page's. Nothing on the screen moves. A selection
     * ends with it, as when its page is left. Returns whether the page has the focus.
     */
    @MainThread
    fun focusOn(pageId: String): Boolean {
        checkMainThread("PageView.focusOn")
        if (pageId == currentPageId) return true
        val strip = vertical.strip?.takeIf { pageId in it } ?: return false
        synchronized(pageLock) {
            val view = stripView()
            if (disposed || view == null) return false
            val placed = strip.placed(pageId)
            transformPreview = transformPreview?.let {
                TransformPreview(it.bitmap, checkNotNull(stripView(it.viewport)).viewportOf(placed), it.background)
            }
            onPageLeft(currentPageId)
            openPageFlow.value = strip.page(pageId)
            extentFlow.value = extentIn(strip, openPage)
            viewportFlow.value = view.viewportOf(placed)
            followStrip()
            onPageShown(pageId)
        }
        updateContentHeight()
        recordPosition(pageId, viewportFlow.value)
        onFocusMoved(PageRequest(shownRequests.value, pageId, PageMove.FOCUS))
        return true
    }

    /**
     * Once a strip has come to rest: moves the focus to the page at the middle of the view, and
     * records where the view is. Does nothing for a page by itself.
     */
    @MainThread
    fun focusAtCentre() {
        val centre = stripView()?.centrePage?.pageId ?: return
        if (centre == currentPageId) recordPosition(centre, viewportFlow.value) else focusOn(centre)
    }

    /**
     * Moves the focus to the page at the middle of the view if its page has left the screen: a page
     * command is for a page the user sees. Not for while a selection holds the focus.
     */
    @MainThread
    fun keepFocusOnScreen() {
        val view = stripView() ?: return
        if (view.focus !in view.pagesBetween()) focusAtCentre()
    }

    /**
     * Runs [edit] with the focus on [pageId] once that page is loaded: an edit that isn't made on the
     * screen, and so may be off it ([reveal]). Without a load, or once another notebook is shown, it
     * doesn't run.
     */
    @MainThread
    suspend fun withFocusOn(pageId: String, edit: suspend () -> Unit) {
        checkMainThread("PageView.withFocusOn")
        if (!shows(pageId)) return
        // Held meanwhile: else a scroll elsewhere would stop the load.
        pageLeases.acquire(pageId).use {
            // The focus stays where it is during the wait, on a page the user sees.
            pageDataManager.awaitPageLoad(pageId)
            if (focusOn(pageId) && isPageDataLoaded) edit()
        }
    }

    /**
     * If none of [zone], in the coordinates of the page in focus, is on the screen, scrolls the strip
     * to have it in the middle, drawn anew, and returns true. Does nothing for a page by itself.
     */
    @MainThread
    fun reveal(zone: Rect): Boolean {
        checkMainThread("PageView.reveal")
        val shown = toScreenCoordinates(zone)
        if (vertical.strip == null || zone.isEmpty || shown.intersects(0, 0, viewWidth, viewHeight)) return false
        val middle = Offset(zone.exactCenterX() - viewWidth / zoom / 2, zone.exactCenterY() - viewHeight / zoom / 2)
        val isBeside = shown.right <= 0 || shown.left >= viewWidth
        transformPreview = null
        redrawAt(currentPageId, PageViewport(Offset(if (isBeside) middle.x else scroll.x, middle.y), zoom))
        recordPosition(currentPageId, viewportFlow.value)
        return true
    }

    /**
     * The screen as rendered and the viewport it shows, to shelve. During a transform's preview
     * that is the screen the transform started from: the preview's pixels were never rendered.
     */
    private fun renderedScreen(): Pair<Bitmap, PageViewport> =
        transformPreview?.let { it.bitmap to it.viewport } ?: (windowedBitmap to viewportFlow.value)

    private fun renderedBackground(): BackgroundFrame? {
        val preview = transformPreview
        return if (preview == null) windowedBackground else preview.background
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
            vertical.showNone()
        }
        cleanJob()
    }


    // To be removed.
    private fun redrawAll(scope: CoroutineScope) {
        scope.launch(Dispatchers.Main.immediate) {
            val viewRectangle = Rect(0, 0, windowedCanvas.width, windowedCanvas.height)
            drawAreaScreenCoordinates(viewRectangle)
        }
    }

    /**
     * Loads [page]'s strokes and images, and stops waiting for the page shown before. Once they are
     * in, it draws the page again if [redraw] or the background improved, otherwise only its margins.
     */
    private fun loadPage(page: OpenPage, redraw: Boolean) {
        // Only the wait is cancelled; [PageDataManager] decides whether the load itself goes on.
        loadingJob?.cancel()
        val pageId = page.pageId
        logCache.i("Init from persist layer, pageId: $pageId")
        synchronized(pageLock) {
            // Nothing would cancel a wait started after [disposeOldPage], so none starts then.
            if (disposed) return
            loadingJob = coroutineScope.launch(Dispatchers.IO) { awaitPageData(pageId, redraw) }
        }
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
                // Warm the background at the view's zoom, off Main, for the redraw below.
                val shown = openPage
                if (shown.pageId != pageId) return@showSnackDuring false
                shown.backgroundFilePage?.let { filePage ->
                    pageDataManager.renderBackground(pageId, shown.backgroundName, filePage,
                        backgroundRenderWidth(shown.sheet, viewport.value.zoom))
                }
                withContext(Dispatchers.Main) { finishPageLoad(shown, redraw) }
            }
        } catch (_: CancellationException) {
            logCache.d("Stopped waiting for page data: $pageId")
            return
        } catch (e: Exception) {
            logCache.e("Page loading failed: $pageId", e)
            withContext(Dispatchers.Main) { openToInput(pageId) }
        }
        // The post that shows the page also turns the pen on, in that order.
        if (ready) CanvasEventBus.refreshUi.emit(Unit)
    }

    /** Draws [page] with its data, if it is still shown, and opens it to input. Returns whether it did. */
    @MainThread
    private fun finishPageLoad(page: OpenPage, redraw: Boolean): Boolean {
        checkMainThread("PageView.finishPageLoad")
        if (synchronized(pageLock) { disposed || currentPageId != page.pageId }) return false
        val background = page.backgroundFilePage?.let {
            pageDataManager.cachedBackgroundFrame(page.pageId)?.copy(style = page.backgroundStyle)
        }
        val backgroundImproved = background != null && background != windowedBackground
        if (redraw || redrawOnLoad || backgroundImproved) {
            if (!redrawIfLoaded()) return false
        } else {
            redrawAroundSheet()
        }
        return openToInput(page.pageId)
    }

    /** Opens [pageId] to canvas input, if it is still shown. Returns whether it did. */
    @MainThread
    private fun openToInput(pageId: String): Boolean {
        checkMainThread("PageView.openToInput")
        return synchronized(pageLock) {
            if (disposed || currentPageId != pageId) return false
            pageReady = true
            true
        }
    }


    fun addStrokes(strokesToAdd: List<Stroke>) {
        pageDataManager.addStrokes(currentPageId, strokesToAdd)
        updateContentHeight()
    }

    fun applyPageCutOffset(cutLine: List<SimplePointF>, offset: Offset): PageCutMoveResult? {
        if (offset.x < 0 || offset.y < 0) return null

        val (_, previousStrokes) = divideStrokesFromCut(strokes, cutLine)
        if (previousStrokes.isEmpty()) return null

        val movedStrokes = previousStrokes.map { stroke ->
            stroke.copy(
                points = stroke.points.map { point ->
                    point.copy(x = point.x + offset.x, y = point.y + offset.y)
                },
                top = stroke.top + offset.y,
                bottom = stroke.bottom + offset.y,
                left = stroke.left + offset.x,
                right = stroke.right + offset.x
            )
        }

        removeStrokes(strokeIds = previousStrokes.map { it.id })
        addStrokes(movedStrokes)
        drawAreaScreenCoordinates(strokeBounds(previousStrokes + movedStrokes))

        return PageCutMoveResult(
            previousStrokes = previousStrokes,
            movedStrokes = movedStrokes,
        )
    }

    // Completely updates strokes
    fun updateStrokes(strokesToUpdate: List<Stroke>) {
        pageDataManager.updateStrokes(currentPageId, strokesToUpdate)
        updateContentHeight()
    }

    fun removeStrokes(strokeIds: List<String>) {
        pageDataManager.removeStrokes(currentPageId, strokeIds)
        updateContentHeight()
    }

    fun replaceStrokes(removedIds: List<String>, added: List<Stroke>) {
        pageDataManager.replaceStrokes(currentPageId, removedIds, added)
        updateContentHeight()
    }

    fun getStrokes(strokeIds: List<String>): List<Stroke?> {
        return pageDataManager.getStrokes(strokeIds, currentPageId)
    }

    fun addImage(imageToAdd: Image) {
        addImage(listOf(imageToAdd))
    }

    fun addImage(imageToAdd: List<Image>) {
        pageDataManager.addImages(currentPageId, imageToAdd)
        updateContentHeight()
    }

    fun removeImages(imageIds: List<String>) {
        pageDataManager.removeImages(currentPageId, imageIds)
        updateContentHeight()
    }

    // Moves/updates existing images in place (same ids). Mirrors updateStrokes — used for a Move
    // displacement.
    fun updateImages(imagesToUpdate: List<Image>) {
        pageDataManager.updateImages(currentPageId, imagesToUpdate)
        updateContentHeight()
    }

    // Measured and published in one step, so a measurement never overwrites a newer one.
    private fun updateContentHeight() {
        synchronized(pageLock) {
            contentHeightFlow.value = pageDataManager.contentHeight(currentPageId)
        }
    }

    fun getImages(imageIds: List<String>): List<Image?> =
        pageDataManager.getImages(imageIds, currentPageId)


    private fun cleanJob() {
        pageDataManager.cancelLoadingPage(pageId = currentPageId)
        //ensure that snack is canceled, even on dispose of the page.
        loadingJob?.cancel()
    }


    fun drawAreaPageCoordinates(
        pageArea: Rect, // in page coordinates
        ignoredStrokeIds: List<String> = listOf(),
        ignoredImageIds: List<String> = listOf(),
        canvas: Canvas? = null
    ) {
        val areaInScreen = toScreenCoordinates(pageArea)
        drawAreaScreenCoordinates(areaInScreen, ignoredStrokeIds, ignoredImageIds, canvas)
    }

    /*
        provided a rectangle, in screen coordinates, its check
        for all images intersecting it, excluding ones set to be ignored,
        and redraws them. Does not refresh screen/SurfaceView.
     */
    fun drawAreaScreenCoordinates(
        screenArea: Rect,
        ignoredStrokeIds: List<String> = listOf(),
        ignoredImageIds: List<String> = listOf(),
        canvas: Canvas? = null
    ) {
        if (canvas != null) {
            drawPageArea(canvas, screenArea, ignoredStrokeIds, ignoredImageIds, backgroundArea = screenArea)
            return
        }
        checkMainThread("PageView.drawAreaScreenCoordinates")
        // A disposed view has put its bitmap on the shelf.
        val activeCanvas = synchronized(pageLock) { if (disposed) return; windowedCanvas }
        val omitsInk = ignoredStrokeIds.isNotEmpty() || ignoredImageIds.isNotEmpty()
        val fullDraw = screenArea.contains(0, 0, viewWidth, viewHeight)
        val frame = if (fullDraw && !omitsInk) {
            val page = openPage
            pageDataManager.frameForFullDraw(page.pageId, page.backgroundStyle, page.backgroundFilePage != null)
        } else null

        if (fullDraw || omitsInk) windowedBackground = null
        val success = drawWindowedArea(activeCanvas, screenArea, ignoredStrokeIds, ignoredImageIds)
        if (!success) windowedBackground = null
        else if (fullDraw) windowedBackground = frame
    }

    private fun drawWindowedArea(
        canvas: Canvas,
        screenArea: Rect,
        ignoredStrokeIds: List<String>,
        ignoredImageIds: List<String>,
    ): Boolean {
        stripView()?.let { view ->
            val error = vertical.draw(canvas, view, screenArea, ignoredStrokeIds, ignoredImageIds)
            error?.let(::showDrawingError)
            return error == null
        }
        val area = sheetArea
        if (fillsView(area))
            return drawPageArea(canvas, screenArea, ignoredStrokeIds, ignoredImageIds, backgroundArea = screenArea)

        val sheetRect = area.toAndroidRect()
        val onSheet = sheetRect.takeIf { it.intersect(screenArea) }
        canvas.withScale(1f / zoom, 1f / zoom) { drawStrips(this, screenArea, area, viewWidth, viewHeight) }
        val contentArea = if (writeBesideSheet) screenArea else onSheet ?: return true
        return drawPageArea(canvas, contentArea, ignoredStrokeIds, ignoredImageIds, backgroundArea = onSheet)
    }

    /** The sheet of the shown page, or null for an infinite canvas. */
    val sheet: SheetSize?
        get() = openPage.sheet

    /**
     * What the view pans over, in the shown page's coordinates: its sheet, or the strip around it;
     * null for an infinite canvas.
     */
    val panArea: IntRect?
        get() = extentFlow.value.whole

    /** Where [panArea] lies on the screen now; the whole view for an infinite page. */
    val sheetArea: IntRect
        get() = stripView()?.area ?: areaOnView(panArea, viewport.value, viewWidth, viewHeight)

    /**
     * Where the pen works on the screen now: the sheet's area, or the whole view ([writeBesideSheet]).
     * In a strip it [writes] on the pages alone, but a lasso or an eraser may cross the gaps between
     * them: cut there, it would lose its other half.
     */
    fun penArea(writes: Boolean): List<IntRect> = when {
        writeBesideSheet -> listOf(IntRect(0, 0, viewWidth, viewHeight))
        writes -> stripView()?.sheets ?: listOf(sheetArea)
        else -> listOf(sheetArea)
    }

    /** Whether the pen writes, and the page's content shows, on the strips around a sheet too. */
    private val writeBesideSheet: Boolean
        get() = GlobalAppSettings.current.writeBesideSheet

    private fun fillsView(area: IntRect) = area == IntRect(0, 0, viewWidth, viewHeight)

    /** [viewport] framing the shown page's sheet in this view. */
    private fun framed(viewport: PageViewport) =
        framedOnArea(viewport, extentFlow.value.framed, viewWidth, viewHeight)

    /**
     * The screen around the sheet drawn again, after the screen bitmap was moved by a scroll or zoom
     * or when reopening a page from the shelf. Returns whether the view has margins. Around a strip
     * nothing is: what is there moves with the pages.
     */
    @MainThread
    private fun redrawAroundSheet(): Boolean {
        checkMainThread("PageView.redrawAroundSheet")
        if (vertical.strip != null) return false
        val area = sheetArea
        if (fillsView(area)) return false
        for (strip in stripsAround(area, viewWidth, viewHeight)) {
            if (!strip.isEmpty) drawAreaScreenCoordinates(strip)
        }
        return true
    }

    /**
     * Draws the whole page shown again and returns true, once its data is in. Before that it only
     * leaves the redraw to the load: drawn without its strokes, the page would lose its first paint.
     * A strip is always drawn, with the pages that are in.
     */
    @MainThread
    fun redrawIfLoaded(): Boolean {
        checkMainThread("PageView.redrawIfLoaded")
        if (vertical.strip == null && !isPageDataLoaded) {
            redrawOnLoad = true
            return false
        }
        redrawOnLoad = false
        drawAreaScreenCoordinates(Rect(0, 0, viewWidth, viewHeight))
        return true
    }

    /** Draws the page in [screenArea], its background only in [backgroundArea] (none if null). */
    private fun drawPageArea(
        activeCanvas: Canvas,
        screenArea: Rect,
        ignoredStrokeIds: List<String>,
        ignoredImageIds: List<String>,
        backgroundArea: Rect?,
    ): Boolean {
        val pageArea = toPageCoordinates(screenArea)
        val result = drawOnCanvasFromPage(
            page = this,
            canvas = activeCanvas,
            canvasClipBounds = removeScroll(pageArea),
            backgroundClipBounds = backgroundArea?.let { removeScroll(toPageCoordinates(it)) },
            pageArea = pageArea,
            ignoredStrokeIds = ignoredStrokeIds,
            ignoredImageIds = ignoredImageIds,
        ).onError(::showDrawingError)
        return result is AppResult.Success
    }

    private fun showDrawingError(error: DomainError) = snackManager.showOrUpdateSnack(
        SnackConf(text = "Error during drawing page area: ${error.userMessage}", duration = 3000)
    )

    fun alreadyDrawnRectAfterShift(
        movement: IntOffset,
        screenW: Int,
        screenH: Int
    ): Rect {
        val dx = -movement.x
        val dy = -movement.y
        val left = max(0, dx)
        val top = max(0, dy)
        val right = min(screenW, dx + screenW)
        val bottom = min(screenH, dy + screenH)
        return Rect(left, top, right, bottom)
    }

    /** Whether this view is wider than tall, read from its own size rather than the device's. */
    val isLandscape: Boolean
        get() = viewWidth > viewHeight

    /** This device's fit for sheets held as this view is. */
    private fun deviceFit(): FitMode = GlobalAppSettings.current.fitFor(isLandscape)

    /** The zoom the fit in force gives the shown page in this view. */
    private val fitZoom: Float
        get() = fitZoomFor(fitFlow.value, sheet, viewWidth)

    // The part of a scroll step under a screen pixel, carried to the next step. Under half a pixel,
    // whatever is left over from another transform or page only nudges a later step.
    private var scrollRemainder = Offset.Zero

    /**
     * Moves [pageId]'s view from [start] towards [target], at the same zoom, as [commitViewport]
     * fits it: the screen is shifted and only the strips it exposes are drawn. It moves by whole
     * screen pixels, as the screen does, so the screen stays at its viewport; the rest of a step is
     * carried to the next.
     */
    private fun shiftTo(pageId: String, start: PageViewport, target: PageViewport) {
        val wanted = (target.scroll - start.scroll) * start.zoom + scrollRemainder
        val whole = Offset(wanted.x.roundToInt().toFloat(), wanted.y.roundToInt().toFloat())
        scrollRemainder = wanted - whole
        if (whole == Offset.Zero) return
        // The move is cut to what the sheet allows: half a view past its edges at most.
        val next = commitViewport(pageId, PageViewport(start.scroll + whole / start.zoom, start.zoom)) ?: return
        // Rounded, not truncated: a whole step comes back a hair under it in floats.
        val moved = (next.scroll - start.scroll) * start.zoom
        val movement = IntOffset(moved.x.roundToInt(), moved.y.roundToInt())
        if (movement == IntOffset.Zero) return

        val width = windowedBitmap.width
        val height = windowedBitmap.height
        // Shift the existing bitmap content into the spare buffer, reusing it across
        // scroll events. Recreate the spare only if it doesn't match current geometry.
        val shiftedBitmap = viewportBackBuffer?.takeIf {
            it.width == width && it.height == height && it.config == windowedBitmap.config
        } ?: createBitmap(width, height, windowedBitmap.config!!)
        val shiftedCanvas = Canvas(shiftedBitmap)
        shiftedCanvas.drawBitmap(windowedBitmap, -movement.x.toFloat(), -movement.y.toFloat(), null)

        // Swap in the shifted bitmap; the old live buffer becomes the next spare.
        viewportBackBuffer = windowedBitmap
        windowedBitmap = shiftedBitmap
        windowedCanvas.setBitmap(windowedBitmap)
        windowedCanvas.scale(start.zoom, start.zoom)

        redrawOutsideRect(
            alreadyDrawnRectAfterShift(movement, width, height),
            width,
            height
        )
        redrawAroundSheet()
    }


    /**
     * A zooming transform's preview source: [bitmap] is the screen rendered at [viewport] (when the
     * transform started zooming, or when its fingers last rested). Each step draws it where the
     * current viewport shows it. Belongs to the shown page: a page change drops it.
     */
    private class TransformPreview(val bitmap: Bitmap, val viewport: PageViewport, val background: BackgroundFrame?)

    private var transformPreview: TransformPreview? = null

    /** [start] after [samples], each applied, then fitted to the sheet, in the order the fingers made them. */
    private fun afterSamples(start: PageViewport, samples: List<ScreenTransform>): PageViewport =
        samples.fold(start) { viewport, sample ->
            fittedToArea(applyScreenTransform(viewport, sample), extentFlow.value.whole, viewWidth, viewHeight)
        }

    /**
     * Moves [pageId]'s view by a transform's [samples], if it is still shown: the steps of a
     * one-finger scroll, a two-finger drag or a pinch. Until the transform zooms, the screen is
     * shifted and only what it exposes drawn ([shiftTo]). From then on it is shown as a preview:
     * the screen the transform started zooming from, scaled and moved to where the new viewport
     * shows it, on white where it does not reach. Nothing is rendered, so a step costs one bitmap
     * draw; [settleTransform] renders the page.
     */
    @MainThread
    suspend fun previewTransform(pageId: String, samples: List<ScreenTransform>) {
        checkMainThread("PageView.previewTransform")
        waitForDrawingWithSnack()
        val start = viewportStart(pageId) ?: return
        val target = afterSamples(start, samples)
        if (transformPreview == null && samples.all { it.scaleFactor == 1f }) return shiftTo(pageId, start, target)

        val next = commitViewport(pageId, target) ?: return
        val preview = transformPreview ?: startPreview(start)
        windowedBitmap.eraseColor(Color.WHITE)
        // setBitmap resets the matrix: the preview is drawn in screen pixels, then the page's zoom is set.
        windowedCanvas.setBitmap(windowedBitmap)
        windowedCanvas.drawBitmap(preview.bitmap, preview.viewport.screenTransformTo(next), null)
        windowedCanvas.scale(next.zoom, next.zoom)
        log.d("Transform preview: $start -> $next")
    }

    /** The screen as it is, at [viewport], becomes the preview's source; the view draws into the spare buffer. */
    private fun startPreview(viewport: PageViewport): TransformPreview {
        val source = windowedBitmap
        windowedBitmap = viewportBackBuffer?.takeIf {
            it.width == source.width && it.height == source.height && it.config == source.config
        } ?: createBitmap(source.width, source.height, source.config!!)
        viewportBackBuffer = null
        return TransformPreview(source, viewport, windowedBackground).also { transformPreview = it }
    }

    /**
     * Renders [pageId] where the preview has taken it, while the fingers rest, and makes that the
     * preview's source: the next steps scale a rendered screen, not the one the zoom started from.
     * Does nothing without a preview. Returns whether it rendered.
     */
    @MainThread
    suspend fun refinePreview(pageId: String): Boolean {
        checkMainThread("PageView.refinePreview")
        waitForDrawingWithSnack()
        val preview = transformPreview ?: return false
        val viewport = viewportStart(pageId) ?: return false
        // Rendered into the old source, which then is the screen: a new bitmap, so the refresh
        // that follows is not taken for one of the screen already shown.
        val previewScreen = windowedBitmap
        windowedBitmap = preview.bitmap
        windowedBackground = preview.background
        windowedCanvas.setBitmap(windowedBitmap)
        windowedCanvas.scale(viewport.zoom, viewport.zoom)
        drawAreaScreenCoordinates(Rect(0, 0, windowedBitmap.width, windowedBitmap.height))
        // The preview screen, no longer shown, takes a copy as the new source.
        Canvas(previewScreen).drawBitmap(windowedBitmap, 0f, 0f, null)
        transformPreview = TransformPreview(previewScreen, viewport, windowedBackground)
        log.d("Transform preview rendered at $viewport")
        return true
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
        val preview = transformPreview
        // A transform that only panned was drawn as it went; its last pans are drawn the same way.
        if (preview == null && snapPivotPx == null && samples.all { it.scaleFactor == 1f }) {
            if (samples.isNotEmpty()) previewTransform(pageId, samples)
            return
        }
        // The preview's source is no longer shown: it is the next spare buffer.
        if (preview != null) {
            if (viewportBackBuffer == null) viewportBackBuffer = preview.bitmap
            transformPreview = null
        }
        val moved = afterSamples(start, samples)
        val zoom = if (snapPivotPx != null) snappedZoom(moved.zoom, fitZoom) else moved.zoom
        val settled = if (snapPivotPx == null || zoom == moved.zoom) moved else {
            val snap = ScreenTransform(scaleFactor = zoom / moved.zoom, zoomPivotPx = snapPivotPx)
            // The snapped zoom exactly, not as rounded through the factor.
            applyScreenTransform(moved, snap).copy(zoom = zoom)
        }
        log.d("Settling: $start -> $settled")
        redrawAt(pageId, settled)
    }

    /**
     * Takes [pageId], if it is still shown, to the fit in force: its zoom, back at the page's left
     * edge and keeping the vertical scroll, with the sheet framed ([framedOnSheet]).
     */
    @MainThread
    suspend fun resetView(pageId: String) {
        checkMainThread("PageView.resetView")
        // Drawn before its data is in, the page would lose its first paint: the reset waits for
        // the load.
        synchronized(pageLock) { loadingJob }?.join()
        waitForDrawingWithSnack()
        // After the last wait, in the main-thread task that redraws: whichever showing of the page
        // is up now has its data, or the reset is dropped (a failed load, another page shown).
        // A strip has no first paint to lose.
        if (!pageReady && vertical.strip == null) return
        val start = viewportStart(pageId) ?: return
        redrawAt(pageId, framed(PageViewport(Offset(0f, start.scroll.y), fitZoom)))
    }

    /**
     * Puts this device's fit for the view's orientation, as saved now, in force and takes [pageId] to
     * it, if it is still shown. Read when it runs, so a choice saved for one orientation never lands
     * on a view rotated meanwhile.
     */
    @MainThread
    suspend fun refit(pageId: String) {
        checkMainThread("PageView.refit")
        fitFlow.value = deviceFit()
        resetView(pageId)
    }

    /** Moves [pageId]'s view to [target], as fitted by [commitViewport], and redraws it whole. */
    private fun redrawAt(pageId: String, target: PageViewport) {
        val next = commitViewport(pageId, target) ?: return
        // Create a scaled bitmap to represent zoomed view
        val scaledWidth = windowedCanvas.width
        val scaledHeight = windowedCanvas.height
        log.d("Canvas dimensions: width=$scaledWidth, height=$scaledHeight")
        log.d("Bitmap dimensions: width=${windowedBitmap.width}, height=${windowedBitmap.height}")
        log.d("Screen dimensions: width=$SCREEN_WIDTH, height=$SCREEN_HEIGHT")
        log.d("Page View dimension: width=${viewWidth}, height=${viewHeight}")


        val zoomedBitmap = createBitmap(scaledWidth, scaledHeight, windowedBitmap.config!!)

        // Swap in the new zoomed bitmap
//        windowedBitmap.recycle() -- It causes race condition with init from persistent layer
        windowedBitmap = zoomedBitmap
        windowedCanvas.setBitmap(windowedBitmap)
        windowedCanvas.scale(next.zoom, next.zoom)


        // Redraw everything at new zoom level
        val redrawRect = Rect(0, 0, windowedBitmap.width, windowedBitmap.height)

        log.d("Redrawing full logical rect: $redrawRect")
        drawAreaScreenCoordinates(redrawRect)

        log.i("Zoom and redraw completed")
    }


    fun redrawOutsideRect(dstRect: Rect, screenW: Int, screenH: Int) {
        val scaledOverlap = ceil(OVERLAP * zoom.coerceAtLeast(1f)).toInt()

        // Uncovered top band
        if (dstRect.top > 0) {
            val r = Rect(
                0,
                0,
                screenW,
                (dstRect.top + scaledOverlap).coerceAtMost(screenH)
            )
            if (!r.isEmpty) drawAreaScreenCoordinates(r)
        }
        // Uncovered bottom band
        if (dstRect.bottom < screenH) {
            val r = Rect(
                0, (dstRect.bottom - scaledOverlap).coerceAtLeast(0), screenW, screenH
            )
            if (!r.isEmpty) drawAreaScreenCoordinates(r)
        }
        // Uncovered left band
        if (dstRect.left > 0) {
            val r = Rect(
                0,
                (dstRect.top - scaledOverlap).coerceAtLeast(0),
                (dstRect.left + scaledOverlap).coerceAtMost(screenW),
                (dstRect.bottom + scaledOverlap).coerceAtMost(screenH)
            )
            if (!r.isEmpty) drawAreaScreenCoordinates(r)
        }
        // Uncovered right band
        if (dstRect.right < screenW) {
            val r = Rect(
                (dstRect.right - scaledOverlap).coerceAtLeast(0),
                (dstRect.top - scaledOverlap).coerceAtLeast(0),
                screenW,
                (dstRect.bottom + scaledOverlap).coerceAtMost(screenH)
            )
            if (!r.isEmpty) drawAreaScreenCoordinates(r)
        }
    }


    /**
     * Reads the shown page's record again (after a change of its settings, such as its background)
     * and redraws the page, once its data is in. Returns whether it drew. Dropped if another page,
     * or the same page again, was shown meanwhile.
     */
    suspend fun refreshCurrentPage(): Boolean {
        val (pageId, started) = synchronized(pageLock) { currentPageId to showing }
        log.d("Refresh page: $pageId")
        val loaded = OpenPage.load(appRepository, pageId, pageDataManager.getPageRecord(pageId))
        return withContext(Dispatchers.Main) {
            if (synchronized(pageLock) { showing != started }) return@withContext false
            vertical.strip?.replace(loaded)
            openPageFlow.update { it.withLoaded(loaded) }
            requestBackgroundFor(loaded, viewport.value)
            log.i("Refreshed page $pageId, background: ${loaded.backgroundName}")
            redrawIfLoaded()
        }
    }

    fun drawBgToCanvas(canvas: Canvas) = pageBackground.drawForEditor(canvas, openPage, viewport.value)

    private fun requestBackgroundFor(page: OpenPage, viewport: PageViewport) = pageDataManager.setBackgroundRequest(
        page.pageId, page.backgroundName, page.backgroundFilePage, backgroundRenderWidth(page.sheet, viewport.zoom)
    )

    @MainThread
    fun updateDimensions(newWidth: Int, newHeight: Int) {
        checkMainThread("PageView.updateDimensions")
        if (newWidth != viewWidth || newHeight != viewHeight) {
            log.d("Updating dimensions from: $viewWidth x $viewHeight, to: $newWidth x $newHeight")

            viewWidth = newWidth
            viewHeight = newHeight
            viewSizeFlow.value = IntSize(newWidth, newHeight)
            updateCanvasDimensions()
        }
    }

    @MainThread
    private fun updateCanvasDimensions() {
        checkMainThread("PageView.updateCanvasDimensions")
        // A zoom chosen at the old size does not suit the new one, which can be the other way round,
        // with another fit. The shown page goes to the new fit here, the pages left before when they
        // come back ([openingViewport]).
        fitFlow.value = deviceFit()
        transformPreview = null
        commitViewport(openPage.pageId, framed(viewportFlow.value.copy(zoom = fitZoom)))
        // Blank at the new size, rather than read from disk on the main thread; the redraw below
        // fills it.
        val zoom = viewportFlow.value.zoom
        windowedBackground = null
        windowedBitmap = createBitmap(viewWidth, viewHeight).apply { eraseColor(Color.WHITE) }
        windowedCanvas = Canvas(windowedBitmap).apply { scale(zoom, zoom) }
        viewportBackBuffer = null
        // TODO: it might be worth to do it
        //  by redrawing only part of the screen, like in scroll and zoom.
        coroutineScope.launch {
            CanvasEventBus.forceUpdate.emit(Unit)
        }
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
        synchronized(pageLock) { viewportFlow.value.takeIf { !disposed && shows(pageId) } }

    /**
     * Sets [pageId]'s viewport to [target], [fittedToArea] to its sheet, and records its scroll, both axes,
     * for saving, if [pageId] is shown and has a record. Returns the viewport set, which a step that
     * reuses the screen bitmap has to move it to. Returns null, changing nothing, otherwise: another
     * page is shown, no page is shown yet, the page is missing, or the view is disposed.
     *
     * In a strip it is the viewport of the page in focus, as in [viewportStart]. Its scroll is
     * recorded once the strip rests ([focusAtCentre]): on the way the page may leave the screen.
     */
    @MainThread
    private fun commitViewport(pageId: String, target: PageViewport): PageViewport? {
        checkMainThread("PageView.commitViewport")
        val next = synchronized(pageLock) {
            if (disposed || !shows(pageId) || openPage.record == null) return null
            val fitted = fittedToArea(target, extentFlow.value.whole, viewWidth, viewHeight)
            // A preview's steps may be under a pixel, and no page is drawn at them.
            val next = if (transformPreview != null) fitted else stripView(fitted)?.onWholePixels() ?: fitted
            next.also { viewportFlow.value = it }
        }
        if (vertical.strip == null) recordPosition(pageId, next)
        else {
            vertical.forgetPickedFrom()
            followStrip()
        }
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

    private fun removeScroll(rect: Rect): Rect {
        return rect - scroll
    }

    fun toScreenCoordinates(rect: Rect): Rect = viewport.value.toScreen(rect)

    private fun toPageCoordinates(rect: Rect): Rect = viewport.value.toPage(rect)

    suspend fun waitForDrawingWithSnack() {
        if (drawingInProgress.isLocked) {
            snackManager.runWithSnack("Waiting for drawing to finish…", resultDurationMs = 0) {
                waitForDrawing()
                "Drawing finished"
            }
        }
    }
}
