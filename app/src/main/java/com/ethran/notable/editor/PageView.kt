package com.ethran.notable.editor


import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.core.graphics.createBitmap
import androidx.core.graphics.transform
import com.ethran.notable.R
import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.BackgroundFrame
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.PageEdit
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.canvas.CanvasEventBus.drawingInProgress
import com.ethran.notable.editor.canvas.CanvasEventBus.waitForDrawing
import com.ethran.notable.editor.drawing.ContentPainter
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import com.ethran.notable.editor.drawing.contentBounds
import com.ethran.notable.editor.drawing.stripsAround
import com.ethran.notable.editor.notebook.NotebookStrip
import com.ethran.notable.editor.notebook.ShownPages
import com.ethran.notable.editor.notebook.StripSession
import com.ethran.notable.editor.notebook.StripViewport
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
 * The editor's view of a page, or of a notebook's pages as one strip with one of them in focus ([StripSession]): it
 * decides which page is shown, and has it loaded, moved and drawn in the right order.
 * [ViewportController] knows where the view is, [ScreenBuffers] what is on the screen; [PagePreparer] and
 * [PageRenderer] draw the page, which [PageDataManager] loads and keeps.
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
     * Called with each page this view starts showing, by itself or in its notebook's strip, once it
     * holds the page's lease: the moment the page left is swapped out, before the new page takes input.
     * It runs on the main thread under the view's page lock, so it must not call back into the view.
     */
    private val onPageShown: (pageId: String, inStrip: Boolean) -> Unit = { _, _ -> },
    /**
     * Called with each page this view leaves or is disposed on, once its bitmap is on the shelf.
     * Runs like [onPageShown].
     */
    private val onPageLeft: (pageId: String) -> Unit = {},
    /**
     * Called when the view has moved the focus along a notebook's strip, or the strip's pages have changed around it,
     * without a [changePage]: the rest of the editor
     * has to follow. The request has the number of the last one shown. Runs on the main thread.
     */
    private val onFocusMoved: (PageRequest) -> Unit = {},
    /** The ids of the ink an open selection has lifted off the page: the page is drawn without it. */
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

    // Held while another page or strip is being shown.
    private val switching = Mutex()

    private val shownRequestsFlow = MutableStateFlow(0L)

    /**
     * The number of the latest page request ([changePage]) whose page this view swapped in, in the
     * same main-thread step that installs its frame; a request for the page shown counts at once.
     */
    val shownRequests: StateFlow<Long> = shownRequestsFlow.asStateFlow()

    // The lease on a page shown by itself, taken by [showPrepared]. [stripSession] has those on a strip's pages.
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

    /** Draws the strokes and images of the pages this view shows. */
    internal val contentPainter = ContentPainter(context)

    // The notebook shown as one strip, if one is. The page shown is then its page in focus: page commands go to it, and
    // the viewport is in its coordinates.
    private val stripSession =
        StripSession(coroutineScope, pageDataManager, pageLeases, appRepository, firstPaint, contentPainter, onPageRead = ::showReadPage)

    // Where this view is on the page shown. [showPrepared] and [showInStrip] put it there together with the page. Scroll
    // and zoom steps move it through [commitViewport].
    private val viewportController = ViewportController(openPageFlow, stripSession.strips, viewWidth, viewHeight)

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

    /** What the view pans over, in page coordinates: the [sheet], or the strip around it; null for an infinite canvas. */
    val panArea: IntRect? get() = viewportController.area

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

    /** Where the strip's last page ends on the screen ([StripViewport.end]); null for a page by itself. To be collected on the main thread. */
    val stripEnd: Flow<IntOffset?> = combine(restingViewport, stripSession.strips, openPageFlow) { _, _, _ ->
        viewportController.stripAt()?.end // rather than from the values here, which come one after the other
    }.distinctUntilChanged()

    /** Scroll and zoom are allowed only once [pageReady]. */
    val isTransformationAllowed: Boolean
        get() = openPage.isTransformationAllowed && pageReady

    /** Whether the shown page's strokes and images are loaded. */
    val isPageDataLoaded: Boolean
        get() = pageDataManager.validatePageDataLoaded(currentPageId)

    // Pages of the strip with edits that [onPageLeft] hasn't heard of.
    private val editedInStrip = HashSet<String>()

    private val pageReadyFlow = MutableStateFlow(false)

    /**
     * Whether the shown page's load has ended, even failed: it can be scrolled and zoomed from then on. A strip can be at
     * once, over pages still loading.
     */
    val pageReady: Boolean
        get() = pageReadyFlow.value

    /**
     * Whether the strokes and images shown can't be changed now ([readOnlyReason]). The pen stays off, nothing can be
     * selected, and [History][com.ethran.notable.editor.state.History] makes no edit.
     */
    val isReadOnly: Boolean
        get() = readOnlyReason != null

    /** The message that says why nothing can be changed now: not all pages in view are loaded. Null if it can be. */
    @get:StringRes
    val readOnlyReason: Int?
        get() = if (pageReady) stripSession.readOnlyReason else R.string.page_still_loading

    /** Waits until the page shown by then is [ready][pageReady]. */
    suspend fun awaitReady() {
        val _ = pageReadyFlow.first { it }
    }

    /** Which showing of a page is up: a new number at each page shown, the same page again too. */
    val currentShowing: Long
        get() = synchronized(pageLock) { showing }

    // Height the shown page's content needs, in page coordinates.
    private val contentHeightFlow = MutableStateFlow(SCREEN_HEIGHT)
    val contentHeight: StateFlow<Int> = contentHeightFlow.asStateFlow()


    val currentPageNumber: Int
        get() = openPage.pageNumber

    private val renderer = PageRenderer(pageDataManager, contentPainter, pageBackground)
    internal val preparer = PagePreparer(coroutineScope, pageDataManager, contentPainter, pageBackground)

    /** Whether there is newer input to show ([PagePreparer.isInputWaiting]). Main thread only. */
    var isInputWaiting by preparer::isInputWaiting

    init {
        coroutineScope.launch(Dispatchers.IO) {
            log.i("PageView init with initial pageId: $initialPageId")
            if (!switchToPage(PageRequest(0, initialPageId), skipIfReplaced = false)) return@launch

            launch { stripSession.changes.collect { switching.withLock { followNotebook(it) } } }
            requested.collect { request ->
                switching.withLock {
                    if (request.pageId != currentPageId) switchToPage(request)
                    else withContext(Dispatchers.Main) { markShown(request.number) }
                }
            }
        }
    }

    /**
     * Asks the view to show [newPageId]. **It doesn't notify the UI about the change.**
     *
     * Page changes run one at a time, in the order they are asked for; when several are asked for
     * while one runs, only the last of them is shown (see [switchToPage]). One that isn't newer than the
     * last one shown is this view's own, back from [onFocusMoved].
     */
    fun changePage(request: PageRequest) {
        if (request.number <= shownRequests.value) return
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
        log.d("changePage Entry: $currentPageId -> ${request.pageId}, request ${request.number}")
        val strip = stripSession.stripFor(request.pageId) ?: return switchToSinglePage(request, skipIfReplaced)
        return switchInStrip(strip, request.pageId, request.number, skipIfReplaced)
    }

    /** [switchToPage] for a page shown by itself. */
    @IgnorableReturnValue
    private suspend fun switchToSinglePage(request: PageRequest, skipIfReplaced: Boolean): Boolean {
        val pageId = request.pageId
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
     * render a changed PDF background the page will open with.
     */
    suspend fun firstBitmap(pageId: String): Bitmap {
        ensureNotMainThread("PageView.firstBitmap")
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
            stripSession.clear()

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
            pageReadyFlow.value = false
            openPageFlow.value = page
            viewportController.show(page.pageId, shown)
            // Under the lock, so no page is reported after [disposeOldPage] returns.
            onPageShown(page.pageId, false)
            // [onPageShown] may have closed the view.
            if (disposed) return null
        }
        markShown(request)
        updateContentHeight()
        return page
    }

    /**
     * [switchToPage] for page [pageId] of [strip], with the number of the request: shows the strip there, or, if [pageId] is
     * null, where the view is now. A page that isn't in memory is drawn as its preview, and again once it has loaded.
     */
    private suspend fun switchInStrip(strip: NotebookStrip, pageId: String?, number: Long, skipIfReplaced: Boolean): Boolean {
        val previews = stripSession.prepareToShow(strip, withContext(Dispatchers.Main) { viewOn(strip, pageId) })
        return withContext(Dispatchers.Main) {
            // Checked where the page is shown, so no later request comes in between.
            if (skipIfReplaced && requested.value.number != number) return@withContext true
            showInStrip(strip, viewOn(strip, pageId), number, previews, isTurn = pageId != null).also { if (it) postShownPage() }
        }
    }

    @MainThread
    private fun viewOn(strip: NotebookStrip, pageId: String?) =
        stripSession.viewOn(strip, pageId, viewportController.fit, viewportController.size)

    /**
     * The pages of the notebook shown have changed: shows the strip they make [now], where the view is, and tells the rest
     * of the editor. If they make none, the page in focus is shown by itself. A notebook that is gone stays as it was.
     */
    private suspend fun followNotebook(now: NotebookStrip?) {
        val shown = stripSession.strip ?: return
        if (now == null) {
            val isThere = appRepository.pageRepository.getByIds(listOf(currentPageId)).isNotEmpty()
            if (isThere) switchToSinglePage(PageRequest(shownRequests.value, currentPageId), skipIfReplaced = false)
            return
        }
        if (now.notebookId != shown.notebookId || now.looksLike(shown)) return
        log.d("The notebook's pages have changed: ${shown.layout.pages.size} before, ${now.layout.pages.size} now")
        val _ = switchInStrip(now, pageId = null, shownRequests.value, skipIfReplaced = false)
    }

    /**
     * Shows [strip] as [view], with the [previews] of pages not loaded yet: a page was turned to ([isTurn]), or the notebook
     * has changed, over which a selection stays open. Returns false once the view is disposed.
     */
    @MainThread
    private fun showInStrip(
        strip: NotebookStrip, view: StripViewport, request: Long, previews: Map<String, Bitmap>, isTurn: Boolean,
    ): Boolean {
        checkMainThread("PageView.showInStrip")
        val pageId = view.focus.pageId
        stopReading()
        synchronized(pageLock) {
            if (disposed) return false
            leaveShown()
            stripSession.show(strip, view, previews)
            openPageFlow.value = strip.page(pageId)
            viewportController.show(pageId, view.viewport)
            lease?.close()
            lease = null

            // A strip's bitmap never goes on the shelf, which keeps them by page.
            screen.show(createBitmap(viewWidth, viewHeight), zoom, background = null)
            redrawJob?.cancel()
            redrawOnLoad = false
            showing++
            pageReadyFlow.value = true
            // Under the lock, so no page is reported after [disposeOldPage] returns.
            if (isTurn) onPageShown(pageId, true) else onFocusMoved(PageRequest(request, pageId))
            // [onPageShown] may have closed the view.
            if (disposed) return false
        }
        recordPosition(pageId, viewport.value)
        markShown(request)
        drawAreaScreenCoordinates(Rect(0, 0, viewWidth, viewHeight))
        return true
    }

    /** Draws and posts the strip's page [pageId], whose preview or data was just read, if something of it is on the screen. */
    @MainThread
    private fun showReadPage(pageId: String) {
        val isDrawn = redrawPages(setOf(pageId))
        // Once all are loaded the pen comes on, and it waits for a post: also if that page is only next to the view.
        if (isDrawn || !isReadOnly) coroutineScope.launch { CanvasEventBus.refreshUi.emit(Unit) }
    }

    /** The page shown, or all pages of the strip, and where: for whoever works on what is under a place of the screen. */
    val shownPages: ShownPages
        get() = viewportController.stripAt()?.let(::ShownPages) ?: ShownPages(currentPageId, viewport.value)

    /** What shares its undo steps: the strip shown, or the page by itself. */
    val undoScope: String get() = stripSession.strip?.notebookId ?: currentPageId

    /** Whether the view shows [pageId]: by itself, or as a page of the strip, on the screen or not. */
    fun shows(pageId: String): Boolean = stripSession.strip?.contains(pageId) ?: (pageId == currentPageId)

    /**
     * Once a strip has come to rest: moves the focus to the page at the middle of the view, and records where the view is.
     * Nothing moves on the screen. Does nothing for a page by itself.
     */
    @MainThread
    fun focusCentrePage() {
        checkMainThread("PageView.focusCentrePage")
        val strip = stripSession.strip ?: return
        // A zoom under way ends with this too.
        if (screen.zoomPreview != null) return
        val view = viewportController.stripAt() ?: return
        val centre = view.centrePage
        if (centre != view.focus) {
            val drawn = stripSession.pageIdsWithContent
            synchronized(pageLock) {
                if (disposed) return
                openPageFlow.value = strip.page(centre.pageId)
                viewportController.show(centre.pageId, view.viewportOf(centre))
                viewportController.stripAt()?.let(stripSession::onViewMoved)
            }
            redrawExchangedPages(drawn)
            leaveEditedInStrip()
            onFocusMoved(PageRequest(shownRequests.value, centre.pageId))
        }
        recordPosition(currentPageId, viewport.value)
    }

    /**
     * Takes leave of the page shown by itself, if there is one: its bitmap goes on the shelf. Or of the pages edited in
     * the strip. Under [pageLock]; the page's lease is still to be closed.
     */
    private fun leaveShown() {
        leaveEditedInStrip()
        val shown = lease ?: return
        pageDataManager.onExit(shown.pageId, screen.bitmap, screen.bitmapViewport, screen.background)
        onPageLeft(shown.pageId)
    }

    private fun leaveEditedInStrip() {
        editedInStrip.forEach(onPageLeft)
        editedInStrip.clear()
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
            stripSession.clear()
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

    /** Opens [pageId] to canvas input, if it is still shown. Returns whether it did. */
    @MainThread
    private fun openToInput(pageId: String): Boolean {
        checkMainThread("PageView.openToInput")
        return synchronized(pageLock) {
            if (disposed || currentPageId != pageId) return false
            pageReadyFlow.value = true
            true
        }
    }

    /** Makes [edit] on its pages, without drawing it. Returns it as applied ([PageDataManager.applyEdit]). */
    @MainThread
    fun applyEdit(edit: PageEdit): PageEdit {
        checkMainThread("PageView.edit")
        val applied = pageDataManager.applyEdit(edit)
        if (stripSession.strip != null) editedInStrip += applied.pageIds
        updateContentHeight()
        return applied
    }

    /** Draws the pages anew where [edit] changed them. Returns that area of the screen, to post it. */
    @IgnorableReturnValue
    @MainThread
    fun drawEdit(edit: PageEdit): Rect =
        shownPages.screenAreaOf(edit.removed + edit.added).also { drawAreaScreenCoordinates(it) }

    /**
     * As [drawEdit], for an edit made without the user's pen there, by undo or redo: a strip with nothing of it on the
     * screen scrolls to it, and all of the screen is the area then.
     */
    @MainThread
    fun showEdit(edit: PageEdit): Rect {
        // Where ink came, or else where it went. Not both as one: the screen could be between them.
        val areas = listOf(edit.added, edit.removed).map(shownPages::screenAreaOf).filterNot { it.isEmpty }
        val screenArea = Rect(0, 0, viewWidth, viewHeight)
        if (stripSession.strip == null || areas.isEmpty() || areas.any { Rect.intersects(it, screenArea) }) return drawEdit(edit)
        val [x, y] = areas.first().run { toMiddle(left, right, viewWidth) to toMiddle(top, bottom, viewHeight) }
        redrawJob?.cancel() // a zoom that settles would take the view back
        redrawNow(currentPageId, PageViewport(scroll + Offset(x, y) / zoom, zoom))
        focusCentrePage()
        return screenArea
    }

    /** How far to scroll for what is from [start] to [end] to be in the middle of a view [size] long; 0 if it is in view. */
    private fun toMiddle(start: Int, end: Int, size: Int): Float = if (end > 0 && start < size) 0f else (start + end - size) / 2f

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


    fun drawAreaPageCoordinates(pageArea: Rect) = drawAreaScreenCoordinates(toScreenCoordinates(pageArea))

    /*
        provided a rectangle, in screen coordinates, its check
        for all images intersecting it, excluding ones set to be ignored,
        and redraws them. Does not refresh screen/SurfaceView.
        During a zoom another thread draws and shows the whole page instead ([drawPreview]).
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
        val error = renderer.draw(activeCanvas, screenArea, toDraw)
        if (error != null) showDrawError(error)
        if (preparer.readMissingImages(toDraw, screenArea) || error != null) screen.background = null
        else if (fullDraw) screen.background = frame
    }

    /** The page shown, or the strip around it, to be drawn at [viewport]. */
    @MainThread
    internal fun pageToDraw(viewport: PageViewport) = PageToDraw(
        openPage, viewport, viewportController.size, viewportController.stripAt(viewport)?.let(stripSession::toDraw),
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
     * or when reopening a page from the shelf. Returns whether the view has margins. What is around a strip
     * moves with its pages, and isn't drawn again.
     */
    @IgnorableReturnValue
    @MainThread
    private fun redrawAroundSheet(): Boolean {
        checkMainThread("PageView.redrawAroundSheet")
        val area = sheetArea
        if (stripSession.strip != null || viewportController.fillsView(area)) return false
        for (strip in stripsAround(area, viewWidth, viewHeight)) {
            if (!strip.isEmpty) drawAreaScreenCoordinates(strip)
        }
        return true
    }

    /**
     * Draws the pages [pageIds] again, which have loaded or whose background or images have: the page shown if it is one of
     * them, or what the screen shows of them in a strip. Returns whether something is drawn now, to be posted.
     */
    @IgnorableReturnValue
    @MainThread
    fun redrawPages(pageIds: Set<String>): Boolean {
        checkMainThread("PageView.redrawPages")
        val view = viewportController.stripAt() ?: return currentPageId in pageIds && redrawIfLoaded()
        val areas = pageIds.mapNotNull { stripSession.visibleAreaOf(it, view) }
        areas.forEach(::drawAreaScreenCoordinates)
        return areas.isNotEmpty() && screen.zoomPreview == null
    }

    /**
     * Draws the whole page shown again, once its data is in, and returns whether it is drawn now, to be posted.
     * Before that it only leaves the redraw to the load: drawn without its strokes, the page would lose its first
     * paint. A strip is drawn with the pages that are in. During a zoom [drawPreview] draws and posts it.
     */
    @MainThread
    fun redrawIfLoaded(): Boolean {
        checkMainThread("PageView.redrawIfLoaded")
        if (stripSession.strip == null && !isPageDataLoaded) {
            redrawOnLoad = true
            return false
        }
        redrawOnLoad = false
        drawAreaScreenCoordinates(Rect(0, 0, viewWidth, viewHeight))
        return screen.zoomPreview == null
    }

    /**
     * Moves [pageId]'s view from [start] towards [target], at the same zoom, as [commitViewport]
     * fits it: the screen is shifted and only the strips it exposes are drawn. It moves by whole
     * screen pixels, as the screen does, so the screen stays at its viewport; the rest of a step is
     * carried to the next.
     */
    private fun shiftTo(pageId: String, start: PageViewport, target: PageViewport) {
        val step = viewportController.wholePixelStep(start, target) ?: return
        val drawn = stripSession.pageIdsWithContent
        // The move is cut to what the sheet allows: half a view past its edges at most.
        val next = commitViewport(pageId, step) ?: return
        // Rounded, not truncated: a whole step comes back a hair under it in floats.
        val moved = (next.scroll - start.scroll) * start.zoom
        val movement = IntOffset(moved.x.roundToInt(), moved.y.roundToInt())
        if (movement == IntOffset.Zero) return

        screen.shiftBy(movement, start.zoom, ::drawAreaScreenCoordinates)
        redrawAroundSheet()
        redrawExchangedPages(drawn)
    }

    /**
     * Draws the strip's pages again that are on the screen and have got their content or lost it since [drawn] were those
     * with it. Only zoomed far out are there any: more pages show than are kept loaded.
     */
    private fun redrawExchangedPages(drawn: Set<String>) {
        val now = stripSession.pageIdsWithContent
        if (now != drawn) redrawPages((drawn - now) + (now - drawn))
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
        val drawn = previewViewport(requested, preview.requestedZoom)
        val bitmap = screen.takeSpare()
        bitmap.setHasAlpha(false) // so that the steps copy it to the screen, and don't blend it
        val wholeScreen = Rect(0, 0, bitmap.width, bitmap.height)
        val toDraw = pageToDraw(drawn)
        val error = withContext(Dispatchers.Default) {
            renderer.draw(Canvas(bitmap).apply { scale(drawn.zoom, drawn.zoom) }, wholeScreen, toDraw)
        }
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
        if (drawn != requested) previewRequests.trySend(Unit)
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
            // Drawn before its data is in, the page would lose its first paint.
            if (pageReady) redrawNow(pageId, target)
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
            stripSession.strip?.replace(loaded)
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
     * The viewport for a scroll or zoom step that began on [pageId] to start from, or null if the view
     * doesn't [show][shows] that any more or is disposed.
     *
     * A step reads it once it has waited for drawing, and commits through [commitViewport] without
     * suspending again. Steps, page swaps and resizes all run on the main thread, so nothing changes
     * the viewport in between.
     */
    private fun viewportStart(pageId: String): PageViewport? =
        synchronized(pageLock) { viewport.value.takeIf { !disposed && shows(pageId) } }

    /**
     * Moves the view to [target], as far as the sheet allows ([ViewportController.moveTo]), and records
     * its scroll, both axes, for saving, if [pageId] is shown and has a record. A strip's is recorded
     * once it rests ([focusCentrePage]): on the way its page may leave the screen. Returns the
     * viewport set, which a step that reuses the screen bitmap has to move it to. Returns null,
     * changing nothing, otherwise: another page is shown, no page is shown yet, the page is missing,
     * or the view is disposed.
     */
    @MainThread
    private fun commitViewport(pageId: String, target: PageViewport, isDrawn: Boolean = true): PageViewport? {
        checkMainThread("PageView.commitViewport")
        val next = synchronized(pageLock) {
            if (disposed || !shows(pageId) || openPage.record == null) return null
            viewportController.moveTo(target, isDrawn)
        }
        if (stripSession.strip == null) recordPosition(pageId, next) else viewportController.stripAt()?.let(stripSession::onViewMoved)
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
