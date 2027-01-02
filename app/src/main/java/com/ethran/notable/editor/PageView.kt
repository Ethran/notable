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
import androidx.core.graphics.toRect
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
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import com.ethran.notable.editor.drawing.contentBounds
import com.ethran.notable.editor.drawing.drawStrips
import com.ethran.notable.editor.drawing.largestInkBounds
import com.ethran.notable.editor.drawing.stripsAround
import com.ethran.notable.editor.drawing.drawOnCanvasFromPage
import com.ethran.notable.editor.utils.imageBounds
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
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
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
    /** The ids of the ink an open selection has lifted off the page: the page is drawn without it. */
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

    private val zoomPreviewFlow = MutableStateFlow<ZoomPreview?>(null)
    private var zoomPreview by zoomPreviewFlow::value

    /** [viewport], but during a zoom as it was before: for what needn't follow each of its steps, and would slow them down. */
    val restingViewport: StateFlow<PageViewport> =
        combine(viewportFlow, zoomPreviewFlow) { viewport, preview -> preview?.start ?: viewport }
            .stateIn(coroutineScope, SharingStarted.Eagerly, PageViewport())

    // The shown page's sheet, set with the page by [showPrepared].
    private val shownSheetFlow = MutableStateFlow<SheetSize?>(null)

    // The view's size, set with [viewWidth] and [viewHeight] by [updateDimensions]: what the sheet's
    // place and the fit depend on besides the page and the viewport.
    private val viewSizeFlow = MutableStateFlow(IntSize(viewWidth, viewHeight))

    /**
     * Where the pen writes on the screen ([penArea]), each time it moves: with the viewport, or
     * with the page shown, which may be at an equal viewport.
     */
    val penAreas: Flow<IntRect> = combine(shownSheetFlow, viewportFlow, viewSizeFlow) { sheet, viewport, size ->
        penAreaFor(sheetAreaFor(sheet, viewport, size.width, size.height), size.width, size.height)
    }.distinctUntilChanged()

    // The fit in force: this device's setting for the view's orientation. It follows the view, not
    // the page, so it is set when the view is made, resized, or given another fit ([refit]).
    private val fitFlow = MutableStateFlow(deviceFit())

    /** The shown page's sheet, the fit in force, and whether the view is off it, as they change. */
    val viewFit: Flow<ViewFit> =
        combine(shownSheetFlow, fitFlow, viewportFlow, viewSizeFlow) { sheet, fit, viewport, size ->
            ViewFit(sheet, fit, isOffFit = isOffFit(viewport, sheet, fit, size))
        }.distinctUntilChanged()

    /**
     * Whether [viewport] is away from where [fit] puts a page with [sheet] in a view of [size]: at
     * another zoom, or, panned, no longer framing the sheet ([framedOnSheet]).
     */
    private fun isOffFit(viewport: PageViewport, sheet: SheetSize?, fit: FitMode, size: IntSize): Boolean {
        val framed = framedOnSheet(viewport, sheet, size.width, size.height).scroll
        return abs(viewport.zoom - fitZoomFor(fit, sheet, size.width)) > ZOOM_APPROX_EPSILON ||
            (viewport.scroll - framed).getDistance() > FRAMED_SLACK_PX
    }

    // Top left corner of the view, in page coordinates.
    val scroll: Offset
        get() = viewportFlow.value.scroll

    val zoom: Float
        get() = viewportFlow.value.zoom

    // Pages this view has shown and left, with the viewport they had. Guarded by pageLock.
    private val leftPages = HashMap<String, LeftViewport>()

    /** Scroll and zoom are allowed only once [pageReady]. */
    val isTransformationAllowed: Boolean
        get() = openPage.isTransformationAllowed && pageReady

    /** Whether the shown page's strokes and images are loaded. */
    val isPageDataLoaded: Boolean
        get() = pageDataManager.validatePageDataLoaded(currentPageId)

    /** Whether the shown page's load has ended, even failed, and the page takes canvas input. */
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

    /** Draws the strokes and images of the pages this view shows. */
    internal val contentPainter = ContentPainter(context)

    /** The shown page's content in [area], without what an open selection has lifted off the page. */
    internal fun contentToDraw(area: Rect): PageContent {
        val lifted = liftedIds()
        val content = pageDataManager.getContent(currentPageId)
        return PageContent(
            strokes = content.strokes.filter { it.id !in lifted && largestInkBounds(it).intersect(area) },
            images = content.images.filter { it.id !in lifted && imageBounds(it).toRect().intersect(area) },
        )
    }

    init {
        coroutineScope.launch(Dispatchers.IO) {
            log.i("PageView init with initial pageId: $initialPageId")
            if (!switchToPage(PageRequest(0, initialPageId), skipIfReplaced = false)) return@launch

            requested.collect { request ->
                if (request.pageId != currentPageId) switchToPage(request)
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
        log.d("changePage requested: $currentPageId -> ${request.pageId}, request ${request.number}")
        requested.value = request
    }

    private fun markShown(number: Long) = shownRequestsFlow.update { max(it, number) }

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

        // Refresh UI without waiting for drawing.
        // TODO: Problem: Sometimes refreshUi had a problem with proper refreshing screen,
        //  using function that does not wait for drawing mostly solved the problem.
        //  but there might be still bugs with it.
        coroutineScope.launch(Dispatchers.Main) {
            // If we do it with main.immediate then it wont work.
            CanvasEventBus.refreshUiImmediately.emit(Unit)
        }
        return true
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
     * render a changed PDF background the page will open with.
     */
    suspend fun firstBitmap(pageId: String): Bitmap {
        ensureNotMainThread("PageView.firstBitmap")
        val edited = pageDataManager.hasUnsavedEdits(pageId)
        val page = OpenPage.load(appRepository, pageId, pageDataManager.getPageRecord(pageId))
        return firstPaint.firstBitmap(page, viewportToShow(page), viewWidth, viewHeight, edited)
    }

    private fun viewportToShow(page: OpenPage): PageViewport = openingViewport(
        left = synchronized(pageLock) { leftPages[page.pageId] },
        saved = Offset((page.record?.positionX ?: 0).toFloat(), (page.record?.positionY ?: 0).toFloat()),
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
            if (previous != null) {
                leftPages[previous.pageId] = LeftViewport(viewportFlow.value, viewWidth, viewHeight)
                pageDataManager.onExit(previous.pageId, windowedBitmap, bitmapViewport, windowedBackground)
                onPageLeft(previous.pageId)
            }
            lease = pageLeases.acquire(page.pageId)
            previous?.close()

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
            dropTransform()

            redrawOnLoad = false
            showing++
            pageReady = false
            openPageFlow.value = page
            shownSheetFlow.value = page.sheet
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
            lease?.let {
                pageDataManager.onExit(it.pageId, windowedBitmap, bitmapViewport, windowedBackground)
                onPageLeft(it.pageId)
            }
            disposed = true
            lease?.close()
            lease = null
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
        // Only the wait is cancelled; [PageDataManager] decides whether the load itself goes on.
        loadingJob?.cancel()
        recordingJob?.cancel()
        stopReadingImages()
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
                contentPainter.recordAndMergeStrokes(pageDataManager.getStrokes(pageId), areaInView(viewport.value))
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
                        recordStrokes(shown, at)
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

    /** Records [page]'s strokes in view at [viewport]: a draw would run their slow pens on the main thread. */
    private suspend fun recordStrokes(page: OpenPage, viewport: PageViewport) = withContext(Dispatchers.Default) {
        val area = areaInView(viewport)
        val strokes = pageDataManager.getStrokesInRectangle(area, page.pageId, byBounds = true)
        contentPainter.recordStrokes(strokes.orEmpty(), area)
    }

    /** Gets ready what [page] shows from files at [viewport]: its background, and its images in view. */
    @MainThread
    private suspend fun prepareFiles(page: OpenPage, viewport: PageViewport) = coroutineScope {
        launch { pageBackground.prepareForEditor(page, viewport) }
        readImages(page.pageId, viewport).join()
    }

    private fun stopReadingImages() = imageJobs.forEach { it.cancel() }

    /**
     * Starts to read [pageId]'s images for [viewport], instead of those for the view before: first the ones in
     * view, after which it calls [whenRead], then the others. Returns the job of those in view, which goes on
     * when nobody waits for it any more.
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
            contentPainter.readOtherImages(pageDataManager.getImages(pageId), viewport.zoom, areaInView(viewport))
        }
        imageJobs = listOf(inView, others)
        return inView
    }

    private fun imagesInView(pageId: String, viewport: PageViewport): List<Image> =
        pageDataManager.getImagesInRectangle(areaInView(viewport), pageId).orEmpty()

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

    /** Makes [edit] on the page shown, without drawing it. Returns it as applied ([PageDataManager.applyEdit]). */
    @MainThread
    fun applyEdit(edit: PageEdit): PageEdit {
        checkMainThread("PageView.edit")
        return pageDataManager.applyEdit(currentPageId, edit).also { updateContentHeight() }
    }

    /** Draws the page anew where [edit] changed it. Returns that area of the screen, to post it. */
    @IgnorableReturnValue
    @MainThread
    fun drawEdit(edit: PageEdit): Rect =
        toScreenCoordinates(contentBounds(edit.removed + edit.added)).also { drawAreaScreenCoordinates(it) }

    // Measured and published in one step, so a measurement never overwrites a newer one.
    private fun updateContentHeight() {
        synchronized(pageLock) {
            contentHeightFlow.value = pageDataManager.contentHeight(currentPageId)
        }
    }

    private fun cleanJob() {
        pageDataManager.cancelLoadingPage(pageId = currentPageId)
        //ensure that snack is canceled, even on dispose of the page.
        loadingJob?.cancel()
        recordingJob?.cancel()
        stopReadingImages()
        previewJob.cancel()
        redrawJob?.cancel()
    }


    fun drawAreaPageCoordinates(pageArea: Rect) = drawAreaScreenCoordinates(toScreenCoordinates(pageArea))

    /*
        provided a rectangle, in screen coordinates, its check
        for all images intersecting it, excluding ones set to be ignored,
        and redraws them. Does not refresh screen/SurfaceView.
        During a zoom another thread draws and shows the whole page instead ([drawPreview]).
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
        val omitsInk = liftedIds().isNotEmpty()
        val fullDraw = screenArea.contains(0, 0, viewWidth, viewHeight)
        val frame = if (fullDraw && !omitsInk) frameForFullDraw() else null

        if (fullDraw || omitsInk) windowedBackground = null
        val error = drawWindowedArea(activeCanvas, screenArea, viewport.value)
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

    /** Draws [screenArea] of the page at viewport [at], from any thread. Returns what went wrong, or null. */
    private fun drawWindowedArea(canvas: Canvas, screenArea: Rect, at: PageViewport): DomainError? {
        val area = sheetAreaFor(sheet, at, viewWidth, viewHeight)
        if (fillsView(area))
            return drawPageArea(canvas, screenArea, backgroundArea = screenArea, at)

        val sheetRect = area.toAndroidRect()
        val onSheet = sheetRect.takeIf { it.intersect(screenArea) }
        canvas.withScale(1f / at.zoom, 1f / at.zoom) { drawStrips(this, screenArea, area, viewWidth, viewHeight) }
        val contentArea = if (writeBesideSheet) screenArea else onSheet ?: return null
        return drawPageArea(canvas, contentArea, backgroundArea = onSheet, at)
    }

    /** The sheet of the shown page, or null for an infinite canvas. */
    val sheet: SheetSize?
        get() = openPage.sheet

    /** Where the shown page's sheet lies on the screen now; the whole view for an infinite page. */
    val sheetArea: IntRect
        get() = sheetAreaFor(sheet, viewport.value, viewWidth, viewHeight)

    /** Where the pen writes on the screen now: the sheet's area, or the whole view ([writeBesideSheet]). */
    val penArea: IntRect
        get() = penAreaFor(sheetArea, viewWidth, viewHeight)

    /** Whether the pen writes, and the page's content shows, on the strips around a sheet too. */
    private val writeBesideSheet: Boolean
        get() = GlobalAppSettings.current.writeBesideSheet

    private fun penAreaFor(sheetArea: IntRect, viewWidth: Int, viewHeight: Int) =
        if (writeBesideSheet) IntRect(0, 0, viewWidth, viewHeight) else sheetArea

    private fun fillsView(area: IntRect) = area == IntRect(0, 0, viewWidth, viewHeight)

    /** [viewport] framing the shown page's sheet in this view. */
    private fun framed(viewport: PageViewport) = framedOnSheet(viewport, sheet, viewWidth, viewHeight)

    /**
     * The screen around the sheet drawn again, after the screen bitmap was moved by a scroll or zoom
     * or when reopening a page from the shelf. Returns whether the view has margins.
     */
    @IgnorableReturnValue
    @MainThread
    private fun redrawAroundSheet(): Boolean {
        checkMainThread("PageView.redrawAroundSheet")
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
     * paint. During a zoom [drawPreview] draws and posts it.
     */
    @MainThread
    fun redrawIfLoaded(): Boolean {
        checkMainThread("PageView.redrawIfLoaded")
        if (!isPageDataLoaded) {
            redrawOnLoad = true
            return false
        }
        redrawOnLoad = false
        drawAreaScreenCoordinates(Rect(0, 0, viewWidth, viewHeight))
        return zoomPreview == null
    }

    /** Draws the page at viewport [at] in [screenArea], its background only in [backgroundArea] (none if null). */
    private fun drawPageArea(
        activeCanvas: Canvas,
        screenArea: Rect,
        backgroundArea: Rect?,
        at: PageViewport,
    ): DomainError? {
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

    /**
     * Whether a draw of [screenArea] lacks images that aren't read yet, or pixels of them. They are then read,
     * and come with a redraw.
     */
    @IgnorableReturnValue
    @MainThread
    private fun readMissingImages(screenArea: Rect): Boolean {
        val at = viewport.value
        val lacksImages = contentPainter.lacksImages(imagesInView(currentPageId, at), at.zoom, at.toPage(screenArea))
        if (lacksImages) readImages(currentPageId, at) { CanvasEventBus.forceUpdate.emit(Unit) }
        return lacksImages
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
            fittedToSheet(applyScreenTransform(viewport, sample), sheet, viewWidth, viewHeight)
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

        val next = commitViewport(pageId, target) ?: return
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
        val drawn = previewViewport(requested, preview.requestedZoom)
        val bitmap = takeSpareBitmap()
        bitmap.setHasAlpha(false) // so that the steps copy it to the screen, and don't blend it
        val screen = Rect(0, 0, bitmap.width, bitmap.height)
        val error = withContext(Dispatchers.Default) {
            drawWindowedArea(Canvas(bitmap).apply { scale(drawn.zoom, drawn.zoom) }, screen, drawn)
        }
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
        if (drawn != requested) previewRequests.trySend(Unit) else readMissingImages(screen)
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
     * edge and keeping the vertical scroll, with the sheet framed ([framedOnSheet]).
     */
    @MainThread
    suspend fun resetView(pageId: String) {
        checkMainThread("PageView.resetView")
        // Drawn before its data is in, the page would lose its first paint: the reset waits for
        // the load.
        synchronized(pageLock) { loadingJob }?.join()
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
            // Drawn before its data is in, the page would lose its first paint.
            if (pageReady) redrawNow(pageId, target)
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
     * Gets ready what the shown page needs to be drawn at [target]: its strokes and, for [FILES_WAIT_MS]
     * at most, its background and images. Those may come later: they then redraw the page.
     */
    private suspend fun prepareRedraw(target: PageViewport) {
        val page = openPage
        val viewport = fittedToSheet(target, page.sheet, viewWidth, viewHeight)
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
            val shown = openPageFlow.updateAndGet { it.withLoaded(loaded) }
            requestBackgroundFor(shown, viewport.value)
            log.i("Refreshed page $pageId, background: ${shown.backgroundName}")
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
        // Blank at the new size, rather than read from disk on the main thread; the redraw below
        // fills it.
        val zoom = viewportFlow.value.zoom
        windowedBackground = null
        windowedBitmap = createBitmap(viewWidth, viewHeight).apply { eraseColor(Color.WHITE) }
        windowedCanvas = Canvas(windowedBitmap).apply { scale(zoom, zoom) }
        dropTransform()
        // TODO: it might be worth to do it
        //  by redrawing only part of the screen, like in scroll and zoom.
        coroutineScope.launch {
            CanvasEventBus.forceUpdate.emit(Unit)
        }
    }


    /**
     * [pageId]'s viewport for a scroll or zoom step to start from, or null if it is not shown or the
     * view is disposed.
     *
     * A step reads it once it has waited for drawing, and commits through [commitViewport] without
     * suspending again. Steps, page swaps and resizes all run on the main thread, so nothing changes
     * the viewport in between.
     */
    private fun viewportStart(pageId: String): PageViewport? =
        synchronized(pageLock) { viewportFlow.value.takeIf { !disposed && currentPageId == pageId } }

    /**
     * Sets [pageId]'s viewport to [target], [fittedToSheet] to its sheet, and records its scroll, both axes,
     * for saving, if [pageId] is shown and has a record. Returns the viewport set, which a step that
     * reuses the screen bitmap has to move it to. Returns null, changing nothing, otherwise: another
     * page is shown, no page is shown yet, the page is missing, or the view is disposed.
     */
    @MainThread
    private fun commitViewport(pageId: String, target: PageViewport): PageViewport? {
        checkMainThread("PageView.commitViewport")
        val next = synchronized(pageLock) {
            val shown = openPage
            if (disposed || shown.pageId != pageId || shown.record == null) return null
            fittedToSheet(target, shown.sheet, viewWidth, viewHeight).also { viewportFlow.value = it }
        }
        recordPosition(pageId, next)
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
