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
import androidx.core.graphics.toRectF
import androidx.core.graphics.transform
import androidx.core.graphics.withScale
import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.BackgroundFrame
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.PageEdit
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.canvas.CanvasEventBus.drawingInProgress
import com.ethran.notable.editor.canvas.CanvasEventBus.waitForDrawing
import com.ethran.notable.editor.drawing.ContentPainter
import com.ethran.notable.editor.drawing.SHEET_EDGE
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import com.ethran.notable.editor.drawing.drawStrips
import com.ethran.notable.editor.drawing.stripsAround
import com.ethran.notable.editor.drawing.drawOnCanvasFromPage
import com.ethran.notable.editor.notebook.NotebookStrip
import com.ethran.notable.editor.notebook.ShownPage
import com.ethran.notable.editor.notebook.ShownPages
import com.ethran.notable.editor.notebook.StripViewport
import com.ethran.notable.editor.notebook.VerticalNotebook
import com.ethran.notable.editor.utils.minus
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.system.measureTimeMillis

const val OVERLAP = 2

// Two zooms within this of each other are the same zoom: a fitted zoom is a division.
private const val ZOOM_APPROX_EPSILON = 0.01f

// How far, in page pixels, a view may be from framing its sheet and still count as framed.
private const val FRAMED_SLACK_PX = 0.5f

// How long a redraw at another zoom waits for what it shows from files: its background and images. Without that the
// page is drawn twice: blurry, then sharp.
private const val FILES_WAIT_MS = 200L

// How long a page drawn during a zoom waits for the next step to show it. Moving fingers make one about every 45 ms.
private const val NEXT_STEP_MS = 50L

/** What the toolbar shows of a [PageView]: the shown page's [sheet], the [fit] in force, and whether the view [isOffFit]. */
data class ViewFit(val sheet: SheetSize?, val fit: FitMode, val isOffFit: Boolean)

/**
 * Manages the state and rendering of what the editor shows: a page by itself, or a notebook's pages as
 * one strip ([VerticalNotebook]) with one of them in focus.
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
     * Called when the view moves the focus along a notebook's strip itself, not for a [changePage], or the
     * notebook's pages changed around it ([followNotebook]): the rest of the editor has to follow. On the
     * main thread.
     */
    private val onFocusMoved: (PageRequest) -> Unit = {},
    /**
     * The strokes and images that a selection has lifted off their pages, by their ids. They float over
     * the view, so it draws the pages without them. Asked for on the main thread, with every drawing.
     */
    private val liftedIds: () -> Set<String> = { emptySet() },
) {
    // TODO: unify width height variable

    val log = ShipBook.getLogger("PageView")
    private val logCache = ShipBook.getLogger("PageViewCache")

    private var loadingJob: Job? = null
    private var recordingJob: Job? = null
    private var imageJobs = emptyList<Job>()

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

    // The lease on a page shown by itself, taken by [showPrepared]. Those of a strip's pages are with [vertical].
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

    // What the view moves over. It is in the shown page's coordinates, and always set with the page.
    private val extentFlow = MutableStateFlow(Extent(sheet = null))

    private val zoomPreviewFlow = MutableStateFlow<ZoomPreview?>(null)
    private var zoomPreview by zoomPreviewFlow::value

    /** [viewport], but during a zoom as it was before: for what needn't follow each of its steps, and would slow them down. */
    val restingViewport: StateFlow<PageViewport> =
        combine(viewportFlow, zoomPreviewFlow) { viewport, preview -> preview?.start ?: viewport }
            .stateIn(coroutineScope, SharingStarted.Eagerly, PageViewport())

    // The view's size, set with [viewWidth] and [viewHeight] by [updateDimensions]: what the fit
    // depends on besides the page and the viewport.
    private val viewSizeFlow = MutableStateFlow(IntSize(viewWidth, viewHeight))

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
            val view = withContext(Dispatchers.Main) { viewportFor(strip, pageId, PageMove.PICK) }
            return vertical.firstBitmap(strip, view)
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
            vertical.clear()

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
            showBitmap(bitmap, shown.zoom, if (prepared.inView) prepared.shelved?.background else null)

            redrawOnLoad = false
            showing++
            pageReady = false
            openPageFlow.value = page
            extentFlow.value = Extent(page.sheet)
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
     * Draws into [bitmap] from now on, which is as large as the view and shows a page at [zoom] with
     * [background]. The spare buffer and a transform's preview belong to the one before.
     */
    private fun showBitmap(bitmap: Bitmap, zoom: Float, background: BackgroundFrame?) {
        windowedBackground = background
        windowedBitmap = bitmap
        windowedCanvas = Canvas(bitmap).apply { scale(zoom, zoom) }
        dropTransform()
    }

    /**
     * Takes leave of the page shown, if there is one: its bitmap goes on the shelf, unless that
     * shows a strip. Under [pageLock]; the page's lease is still to be closed.
     */
    private fun leaveShown() {
        val shown = lease
        if (shown != null) {
            pageDataManager.onExit(shown.pageId, windowedBitmap, bitmapViewport, windowedBackground)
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
            extentFlow.value = strip.extentFrom(currentPageId)
            onStripViewChanged(scrolled = false)
        }
        // The new pages show below where the strip ended, the edge of the first one just above it. A zoom's preview is
        // drawn as it settles.
        val end = stripViewport()?.screenAreaOf(shown.layout.pages.last())?.bottom ?: return true
        val top = max(0, end - SHEET_EDGE)
        if (top < viewHeight && zoomPreview == null) {
            drawAreaScreenCoordinates(Rect(0, top, viewWidth, viewHeight))
            coroutineScope.launch { CanvasEventBus.refreshUi.emit(Unit) }
        }
        return true
    }

    /** Where [move] to page [pageId] takes this view on [strip]. */
    @MainThread
    private fun viewportFor(strip: NotebookStrip, pageId: String, move: PageMove): StripViewport =
        vertical.viewportFor(strip, pageId, move, fitFlow.value, viewSizeFlow.value)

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
            extentFlow.value = strip.extentFrom(page.pageId)
            viewportFlow.value = view.roundedToPixels()
            showing++
            onStripViewChanged(scrolled = false)
            lease?.close()
            lease = null

            // As in [showPrepared], but no bitmap of a strip goes on the shelf or comes from it.
            showBitmap(createBitmap(viewWidth, viewHeight), zoom, background = null)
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

    /** The strip as the view shows it at [viewport] of its page [pageId], or null for a page by itself. */
    private fun stripViewport(viewport: PageViewport = viewportFlow.value, pageId: String = currentPageId): StripViewport? =
        vertical.strip?.let { StripViewport(it.layout, it.placedPage(pageId), viewport, viewWidth, viewHeight) }

    /**
     * Tells [vertical] where the view is, [scrolled] there or jumped, and has it read the pages that show now. It
     * has to follow every change of the viewport, the focus, the size and the strip: a page turn starts from there.
     */
    @MainThread
    private fun onStripViewChanged(scrolled: Boolean = true) {
        vertical.onViewChanged(stripViewport() ?: return, scrolled)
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
        if (drawStripPages(listOf(pageId)) || pageReady && !wasReady && zoomPreview == null)
            coroutineScope.launch { CanvasEventBus.refreshUi.emit(Unit) }
    }

    /** Draws what shows of the strip's pages [pageIds] and of their ink. Returns whether it is drawn now, to be posted. */
    @MainThread
    private fun drawStripPages(pageIds: Collection<String>): Boolean {
        val view = stripViewport() ?: return false
        val shown = pageIds.mapNotNull { view.layout[it] }
            .map { view.visibleAreaOf(it, content = shownPages.screenAreaOf(pageDataManager.getContent(it.pageId))) }
            .filterNot { it.isEmpty }
        shown.forEach { drawAreaScreenCoordinates(it.toAndroidRect()) }
        return shown.isNotEmpty() && zoomPreview == null
    }

    /**
     * Draws the pages [pageIds] again, whose backgrounds have come or changed; in a strip only what shows of them.
     * Returns whether there is something to post.
     */
    @MainThread
    fun redrawBackgrounds(pageIds: Set<String>): Boolean {
        checkMainThread("PageView.redrawBackgrounds")
        return if (vertical.strip == null) redrawIfLoaded() else drawStripPages(pageIds)
    }

    /** Whether [pageId] is on this view: the page shown, or any page of the strip shown. */
    fun shows(pageId: String): Boolean = vertical.strip?.contains(pageId) ?: (pageId == currentPageId)

    /** Whether the view shows a notebook's pages as one strip, not a page by itself. */
    val showsStrip: Boolean get() = vertical.strip != null

    /** Which pages the view shows now, and where. */
    val shownPages: ShownPages
        get() = stripViewport()?.let { ShownPages(it) } ?: ShownPages(currentPageId, viewport.value)

    /** What undo goes through in one line of steps: the edits of the page shown, or of all pages of the strip shown. */
    val undoScope: String get() = vertical.strip?.notebookId ?: currentPageId

    /**
     * Moves the focus to [pageId], another page of [strip], which is shown: from now on page commands go to
     * it, and the viewport is that page's. Nothing on the screen moves.
     */
    private fun focusOn(strip: NotebookStrip, pageId: String) {
        synchronized(pageLock) {
            val view = stripViewport()
            if (disposed || view == null) return
            val placed = strip.placedPage(pageId)
            fun onPlaced(viewport: PageViewport) = checkNotNull(stripViewport(viewport)).viewportOf(placed)
            zoomPreview = zoomPreview?.let { ZoomPreview(it.bitmap, onPlaced(it.viewport), it.requestedZoom, onPlaced(it.start)) }
            leaveFocus()
            openPageFlow.value = strip.page(pageId)
            extentFlow.value = strip.extentFrom(pageId)
            viewportFlow.value = view.viewportOf(placed)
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
        val centre = stripViewport()?.centrePage?.pageId ?: return
        if (centre != currentPageId) focusOn(strip, centre)
        recordPosition(currentPageId, viewportFlow.value)
    }

    /**
     * If nothing of what [edit] changed is on the screen, scrolls the strip to where ink came, or else went,
     * drawn anew, and returns true. Does nothing for a page by itself.
     */
    @MainThread
    fun scrollToEdit(edit: PageEdit): Boolean {
        checkMainThread("PageView.scrollToEdit")
        val view = stripViewport() ?: return false
        // Each by itself: one box around both would lie over a screen between them.
        val areas = listOf(edit.added, edit.removed).map(shownPages::screenAreaOf).filterNot { it.isEmpty }
        if (areas.isEmpty() || areas.any(view::shows)) return false
        // A zoom that is settling would take the view back.
        dropTransform()
        redrawNow(currentPageId, PageViewport(scroll + view.scrollNeededFor(areas.first()) / zoom, zoom))
        focusCentrePage()
        return true
    }

    /** The viewport [windowedBitmap] shows: during a zoom it stays as it was before. */
    private val bitmapViewport: PageViewport
        get() = zoomPreview?.start ?: viewport.value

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
            recordingJob = coroutineScope.launch(Dispatchers.Default) {
                loading.join()
                contentPainter.recordAndMergeStrokes(listOf(pageDataManager.getStrokes(pageId) to areaInView(viewport.value)))
            }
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
                withContext(Dispatchers.Main) {
                    val shown = openPage
                    if (shown.pageId != pageId) return@withContext false
                    val at = viewport.value
                    if (redraw) coroutineScope {
                        launch { prepareFiles(shown, at) }
                        recordStrokes(pageId, at)
                    } else {
                        // Shown with its ink already, the page takes input sooner: it doesn't wait for its images and
                        // recordings. A draw since may have asked for the images, to be repeated with them.
                        if (imageJobs.none { it.isActive }) readImages(pageId, at)
                        pageBackground.prepareForEditor(shown, at)
                    }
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

    /**
     * The pages whose ink is drawn with the view at [viewport] of page [pageId]: that one, or those of the
     * strip that are in, also next to the screen.
     */
    @MainThread
    private fun drawnPages(pageId: String, viewport: PageViewport): List<ShownPage> =
        stripViewport(viewport, pageId)?.let(vertical::drawnPages) ?: listOf(ShownPage(pageId, viewport))

    /** Records the strokes in view at [viewport] of page [pageId]: a draw would run their slow pens on the main thread. */
    @MainThread
    private suspend fun recordStrokes(pageId: String, viewport: PageViewport) {
        val pages = drawnPages(pageId, viewport)
        withContext(Dispatchers.Default) {
            contentPainter.recordStrokes(pages.map {
                val area = areaInView(it.viewport)
                pageDataManager.getStrokesInRectangle(area, it.pageId, byBounds = true).orEmpty() to area
            })
        }
    }

    /** Gets ready what shows from files at [viewport] of [page]: backgrounds, and the images in view. */
    @MainThread
    private suspend fun prepareFiles(page: OpenPage, viewport: PageViewport) = coroutineScope {
        val strip = stripViewport(viewport, page.pageId)
        launch {
            if (strip != null) vertical.prepareBackgrounds(strip) else pageBackground.prepareForEditor(page, viewport)
        }
        readImages(page.pageId, viewport).join()
    }

    /**
     * Stops what is read for the page shown, as another takes its place. Of its load only the wait:
     * [PageDataManager] decides whether that goes on.
     */
    private fun stopReading() {
        loadingJob?.cancel()
        recordingJob?.cancel()
        stopReadingImages()
    }

    private fun stopReadingImages() = imageJobs.forEach { it.cancel() }

    /**
     * Starts to read the images that the view draws at [viewport] of page [pageId], instead of those for the view
     * before: first the ones in view, after which it calls [whenRead], then the others of those pages. Returns the
     * job of those in view, which goes on when nobody waits for it any more.
     */
    @IgnorableReturnValue
    @MainThread
    private fun readImages(pageId: String, viewport: PageViewport, whenRead: suspend () -> Unit = {}): Job {
        stopReadingImages()
        val inView = coroutineScope.launch(Dispatchers.Main) {
            contentPainter.readImages(imagesInView(pageId, viewport), viewport.zoom)
            whenRead()
        }
        val others = coroutineScope.launch(Dispatchers.Main) {
            inView.join()
            val all = imagesOf(pageId, viewport) { pageDataManager.getImages(it.pageId) }
            contentPainter.readOtherImages(all, viewport.zoom, areaInView(viewport))
        }
        imageJobs = listOf(inView, others)
        return inView
    }

    private fun imagesInView(pageId: String, viewport: PageViewport): List<Image> = imagesOf(pageId, viewport) {
        pageDataManager.getImagesInRectangle(areaInView(it.viewport), it.pageId).orEmpty()
    }

    /** The [images] of every page the view draws at [viewport] of page [pageId], in the coordinates of that one. */
    private inline fun imagesOf(
        pageId: String, viewport: PageViewport, images: (ShownPage) -> List<Image>,
    ): List<Image> {
        val all = drawnPages(pageId, viewport).flatMap(images)
        return stripViewport(viewport, pageId)?.run { layout.inCoordinatesOf(focus, PageContent(images = all)).images } ?: all
    }

    /**
     * Whether a draw of [screenArea] lacks images that aren't read yet, or pixels of them. They are then read,
     * and come with a redraw.
     */
    @IgnorableReturnValue
    @MainThread
    private fun readMissingImages(screenArea: Rect): Boolean {
        val pageId = currentPageId
        val viewport = viewport.value
        val lacks = contentPainter.lacksImages(imagesInView(pageId, viewport), viewport.zoom, viewport.toPage(screenArea))
        if (lacks) {
            val pageIds = drawnPages(pageId, viewport).mapTo(HashSet()) { it.pageId }
            readImages(pageId, viewport) { CanvasEventBus.forceUpdate.emit(pageIds) }
        }
        return lacks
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
    fun contentToDraw(pageId: String): PageContent = pageDataManager.getContent(pageId).without(liftedIds())

    fun drawAreaPageCoordinates(pageArea: Rect) = drawAreaScreenCoordinates(toScreenCoordinates(pageArea))

    /**
     * Draws [screenArea] of what is shown anew, without posting it to the screen. During a zoom another thread draws
     * and shows all of it instead ([drawPreview]).
     */
    fun drawAreaScreenCoordinates(screenArea: Rect) {
        checkMainThread("PageView.drawAreaScreenCoordinates")
        if (zoomPreview != null) {
            windowedBackground = null // what was drawn before the zoom is out of date
            previewRequests.trySend(Unit)
            return
        }
        // A disposed view has put its bitmap on the shelf.
        val activeCanvas = synchronized(pageLock) { if (disposed) return; windowedCanvas }
        // A bitmap that lacks some ink is not one to show the page with again.
        val omitsInk = liftedIds().isNotEmpty()
        val fullDraw = screenArea.contains(0, 0, viewWidth, viewHeight)
        val frame = if (fullDraw && !omitsInk) frameForFullDraw() else null

        if (fullDraw || omitsInk) windowedBackground = null
        val strip = stripViewport()
        val error = if (strip == null) drawSinglePage(activeCanvas, screenArea, viewport.value)
        else vertical.draw(activeCanvas, strip, screenArea)
        if (error != null) showDrawError(error)
        if (readMissingImages(screenArea) || error != null) windowedBackground = null
        else if (fullDraw) windowedBackground = frame
    }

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

    /** Draws [screenArea] of a page by itself at viewport [at], from any thread. Returns what went wrong, or null. */
    private fun drawSinglePage(canvas: Canvas, screenArea: Rect, at: PageViewport): DomainError? {
        val area = areaOnView(panArea, at, viewWidth, viewHeight)
        if (fillsView(area)) return drawPageArea(canvas, screenArea, backgroundArea = screenArea, at)

        val sheetRect = area.toAndroidRect()
        val onSheet = sheetRect.takeIf { it.intersect(screenArea) }
        canvas.withScale(1f / at.zoom, 1f / at.zoom) { drawStrips(this, screenArea, area, viewWidth, viewHeight) }
        val contentArea = if (writeBesideSheet) screenArea else onSheet ?: return null
        return drawPageArea(canvas, contentArea, backgroundArea = onSheet, at)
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
        get() = stripViewport()?.area ?: areaOnView(panArea, viewport.value, viewWidth, viewHeight)

    /**
     * Where the pen works on the screen now: the sheet's area, or the whole view ([writeBesideSheet]).
     * In a strip that is one area for all pages, so a stroke over a break stays whole.
     */
    val penArea: IntRect
        get() = if (writeBesideSheet) IntRect(0, 0, viewWidth, viewHeight) else sheetArea

    /** Whether the pen writes around a sheet too, and a page by itself shows what lies there. */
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
    @IgnorableReturnValue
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
        return zoomPreview == null
    }

    /** Whether what is shown can be drawn from its data yet: a strip always, with the pages that are in. */
    internal val isDrawable: Boolean
        get() = vertical.strip != null || isPageDataLoaded

    /** Draws the page at viewport [at] in [screenArea], its background only in [backgroundArea] (none if null). */
    private fun drawPageArea(activeCanvas: Canvas, screenArea: Rect, backgroundArea: Rect?, at: PageViewport): DomainError? {
        val pageArea = at.toPage(screenArea)
        return drawOnCanvasFromPage(
            page = this,
            canvas = activeCanvas,
            viewport = at,
            canvasClipBounds = pageArea - at.scroll,
            backgroundClipBounds = backgroundArea?.let { at.toPage(it) - at.scroll },
            pageArea = pageArea,
        )
    }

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
        // Shift the existing bitmap content into the spare buffer, reusing it across scroll events.
        val shiftedBitmap = takeSpareBitmap()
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
     * What the screen shows during a zoom ([drawScreen]): [bitmap], the page as drawn last, at [viewport]. Belongs to
     * the shown page: a page change drops it. [requestedZoom] is the view's own zoom when that draw began
     * ([previewViewport]), and [start] the viewport before the zoom.
     */
    private class ZoomPreview(
        val bitmap: Bitmap, val viewport: PageViewport, val requestedZoom: Float, val start: PageViewport,
    )

    /**
     * Draws what the screen shows in [area]: the page's bitmap, or during a zoom the page as drawn last, scaled and
     * moved to where the viewport shows it, on white where it doesn't reach.
     */
    @MainThread
    fun drawScreen(canvas: Canvas, area: Rect) {
        val preview = zoomPreview ?: return canvas.drawBitmap(windowedBitmap, area, area, null)
        val toScreen = preview.viewport.screenTransformTo(viewport.value)
        val reached = Rect(0, 0, preview.bitmap.width, preview.bitmap.height).toRectF().transform(toScreen)
        if (!reached.contains(area.toRectF())) canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(preview.bitmap, toScreen, null)
    }

    /**
     * Differs whenever [drawScreen] draws something else: a bitmap gets a new generation id with every change, and no
     * two have the same.
     */
    val screenKey: Any
        @MainThread get() = zoomPreview?.let { it.bitmap.generationId to viewport.value } ?: windowedBitmap.generationId

    // Each asks for a [drawPreview]: after each step of a zoom, and when the page changes during it.
    private val previewRequests = Channel<Unit>(Channel.CONFLATED)
    private val previewJob = coroutineScope.launch(Dispatchers.Main) { for (request in previewRequests) drawPreview() }

    /** Another page or a new size takes the screen: drops what was made for the one before, and a redraw that waits. */
    private fun dropTransform() {
        viewportBackBuffer = null
        zoomPreview = null
        redrawJob?.cancel()
    }

    /** A bitmap like the screen's to draw into: the spare one if it fits, or else a new one. */
    private fun takeSpareBitmap(): Bitmap {
        val current = windowedBitmap
        val spare = viewportBackBuffer?.takeIf {
            it.width == current.width && it.height == current.height && it.config == current.config
        }
        viewportBackBuffer = null
        return spare ?: createBitmap(current.width, current.height, current.config!!)
    }

    /** [start] after [samples], each applied, then fitted to the sheet, in the order the fingers made them. */
    private fun afterSamples(start: PageViewport, samples: List<ScreenTransform>): PageViewport =
        samples.fold(start) { viewport, sample ->
            fittedToArea(applyScreenTransform(viewport, sample), extentFlow.value.whole, viewWidth, viewHeight)
        }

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
        val target = afterSamples(start, samples)
        if (zoomPreview == null && samples.all { it.scaleFactor == 1f }) return shiftTo(pageId, start, target)
        if (target == start) return // a pinch at the end of the zoom: the screen shows this already

        // Its steps may be under a pixel, and a strip isn't drawn at them ([drawPreview]).
        val next = commitViewport(pageId, target, wholePixels = false) ?: return
        if (zoomPreview == null) zoomPreview = ZoomPreview(windowedBitmap, start, start.zoom, start)
        previewRequests.trySend(Unit)
        log.d("Transform preview: $start -> $next")
    }

    /**
     * Draws the page on another thread, where the zoom has taken it by now, for the next steps to show: so what comes
     * into view shows during the zoom. What changes on the page meanwhile asks for another draw.
     */
    private suspend fun drawPreview() {
        val preview = zoomPreview ?: return
        val requested = viewport.value
        val ahead = previewViewport(requested, preview.requestedZoom)
        // A strip's pages lie on whole pixels.
        val drawn = stripViewport(ahead)?.roundedToPixels() ?: ahead
        val bitmap = takeSpareBitmap()
        bitmap.setHasAlpha(false) // so that the steps copy it to the screen, and don't blend it
        val screen = Rect(0, 0, bitmap.width, bitmap.height)
        val canvas = Canvas(bitmap).apply { scale(drawn.zoom, drawn.zoom) }
        val strip = stripViewport(drawn)
        val error = if (strip == null) withContext(Dispatchers.Default) { drawSinglePage(canvas, screen, drawn) }
        else vertical.drawOnOtherThread(canvas, strip, screen)
        // The zoom has ended, or another page has come.
        if (zoomPreview !== preview) return
        if (error != null) showDrawError(error)
        val next = ZoomPreview(bitmap, drawn, requested.zoom, preview.start)
        zoomPreview = next
        if (preview.bitmap !== windowedBitmap) viewportBackBuffer = preview.bitmap
        // While the fingers move, their next step shows it. Shown here too, it would only hold up that step.
        val isMoving = withTimeoutOrNull(NEXT_STEP_MS) { viewport.first { it != requested } } != null
        // Once the fingers are lifted, [redrawAt] draws the page: images asked for here would end its reading of them.
        if (isMoving || zoomPreview !== next || redrawJob?.isActive == true) return
        CanvasEventBus.refreshUiImmediately.emit(Unit)
        // The fingers rest. Scaled up from further out, the page isn't sharp yet. Once it is, its images are read too,
        // not for every zoom on the way.
        if (ahead != requested) previewRequests.trySend(Unit) else readMissingImages(screen)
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
        return afterSamples(requested, listOf(ScreenTransform(scaleFactor = 1f / further, zoomPivotPx = middle)))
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
        if (zoomPreview == null && snapPivotPx == null && samples.all { it.scaleFactor == 1f }) {
            if (samples.isNotEmpty()) previewTransform(pageId, samples)
            return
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
     * edge and keeping the vertical scroll, with the sheet framed ([framedOnArea]).
     */
    @MainThread
    suspend fun resetView(pageId: String) {
        checkMainThread("PageView.resetView")
        // Drawn before its data is in, the page would lose its first paint: the reset waits for
        // the load.
        synchronized(pageLock) { loadingJob }?.join()
        val start = viewportStart(pageId) ?: return
        redrawAt(pageId, framed(PageViewport(Offset(0f, start.scroll.y), fitZoom)))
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
        fitFlow.value = deviceFit()
        resetView(pageId)
    }

    private var redrawJob: Job? = null

    /**
     * Moves [pageId]'s view to [target], as fitted by [commitViewport], and redraws it whole, once what
     * that needs is ready ([prepareRedraw]). Until then it shows what it did before, as a zoom's preview.
     * If another page or a new size takes the screen meanwhile, this is dropped and returns
     * ([dropTransform]): what comes after it, and the pen, don't wait for a screen that is gone.
     */
    private suspend fun redrawAt(pageId: String, target: PageViewport) = coroutineScope {
        // Not the immediate dispatcher: there a cancel would run the caller at once, in the middle of the change.
        redrawJob = launch(Dispatchers.Main) {
            prepareRedraw(target)
            waitForDrawingWithSnack()
            // Drawn before its data is in, a page would lose its first paint. A strip has none to lose.
            if (pageReady || vertical.strip != null) redrawNow(pageId, target)
        }
    }

    @MainThread
    private fun redrawNow(pageId: String, target: PageViewport) {
        // The preview is no longer shown: its bitmap is the next spare buffer.
        zoomPreview?.let { if (viewportBackBuffer == null) viewportBackBuffer = it.bitmap }
        zoomPreview = null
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

    /**
     * Gets ready what the view needs to be drawn at [target]: the strokes and, for [FILES_WAIT_MS] at most,
     * backgrounds and images. Those may come later: they then redraw it.
     */
    private suspend fun prepareRedraw(target: PageViewport) {
        val page = openPage
        val viewport = fittedToArea(target, extentFlow.value.whole, viewWidth, viewHeight)
        try {
            coroutineScope {
                if (!isInputWaiting) filesWait = launch {
                    val _ = withTimeoutOrNull(FILES_WAIT_MS) { prepareFiles(page, viewport) }
                }
                recordStrokes(page.pageId, viewport)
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

    fun drawBgToCanvas(canvas: Canvas, at: PageViewport = viewport.value) = pageBackground.drawForEditor(canvas, openPage, at)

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
            focusCentrePage()
        }
    }

    @MainThread
    private fun updateCanvasDimensions() {
        checkMainThread("PageView.updateCanvasDimensions")
        // A zoom chosen at the old size does not suit the new one, which can be the other way round,
        // with another fit. The shown page goes to the new fit here, the pages left before when they
        // come back ([openingViewport]).
        fitFlow.value = deviceFit()
        val _ = commitViewport(openPage.pageId, framed(viewportFlow.value.copy(zoom = fitZoom)))
        val blank = createBitmap(viewWidth, viewHeight).apply { eraseColor(Color.WHITE) }
        showBitmap(blank, zoom, background = null)
        // At once: whoever resizes the view posts it next. A page still loading stays blank until its load draws it.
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
        synchronized(pageLock) { viewportFlow.value.takeIf { !disposed && shows(pageId) } }

    /**
     * Sets [pageId]'s viewport to [target], [fittedToArea] to its sheet, and records its scroll, both axes,
     * for saving, if [pageId] is shown and has a record. Returns the viewport set, which a step that
     * reuses the screen bitmap has to move it to. Returns null, changing nothing, otherwise: another
     * page is shown, no page is shown yet, the page is missing, or the view is disposed.
     *
     * In a strip it is the viewport of the page in focus, as in [viewportStart], moved to [wholePixels] of the
     * screen, where the strip is drawn. Its scroll is recorded once the strip rests ([focusCentrePage]): on
     * the way the page may leave the screen.
     */
    @MainThread
    private fun commitViewport(pageId: String, target: PageViewport, wholePixels: Boolean = true): PageViewport? {
        checkMainThread("PageView.commitViewport")
        val next = synchronized(pageLock) {
            if (disposed || !shows(pageId) || openPage.record == null) return null
            val fitted = fittedToArea(target, extentFlow.value.whole, viewWidth, viewHeight)
            val next = if (wholePixels) stripViewport(fitted)?.roundedToPixels() ?: fitted else fitted
            next.also { viewportFlow.value = it }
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

    /** The part of the page that the view shows at [viewport], in page coordinates. */
    private fun areaInView(viewport: PageViewport): Rect = viewport.toPage(Rect(0, 0, viewWidth, viewHeight))

    suspend fun waitForDrawingWithSnack() {
        if (drawingInProgress.isLocked) {
            val _ = snackManager.runWithSnack("Waiting for drawing to finish…", resultDurationMs = 0) {
                waitForDrawing()
                "Drawing finished"
            }
        }
    }
}
