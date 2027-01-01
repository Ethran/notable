package com.ethran.notable.editor

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.createBitmap
import androidx.core.graphics.get
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.CachedBackground
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.History
import com.ethran.notable.io.loadBackgroundBitmap
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.TestNotebookSeeder
import com.ethran.notable.testing.createEditorViewModelForTest
import com.ethran.notable.testing.moveViewBy
import com.ethran.notable.testing.movedDown
import com.ethran.notable.testing.pinchAndSettle
import com.ethran.notable.testing.testImage
import com.ethran.notable.testing.testStroke
import com.ethran.notable.testing.waitForCondition
import com.ethran.notable.utils.AppResult
import com.ethran.notable.ui.SnackState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * How a [PageView] views its pages: each page keeps its own scroll and zoom while the view is
 * open, its scroll is saved on both axes once the view is gone, and the content height covers
 * everything on the page.
 */
@RunWith(AndroidJUnit4::class)
class PageViewportTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var data: PageDataTestHarness
    private val viewScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val screen = SCREEN_WIDTH to SCREEN_HEIGHT

    @Before
    fun setUp() {
        // A portrait screen, so a pinch out snaps to a zoom other than 1 on any device.
        SCREEN_WIDTH = 1200
        SCREEN_HEIGHT = 1600
        data = PageDataTestHarness(app)
    }

    @After
    fun tearDown() {
        viewScope.cancel()
        data.close()
        CachedBackground.read = ::loadBackgroundBitmap
        SCREEN_WIDTH = screen.first
        SCREEN_HEIGHT = screen.second
    }

    private suspend fun seedPages(count: Int): List<String> =
        TestNotebookSeeder.seedNotebook(data.db, pageCount = count, strokesPerPage = 5).pageIds

    // Shared by every view of a test, as the app shares one.
    private val pageLeases by lazy { PageLeases(data.pageDataManager) }

    private fun createPageView(pageId: String, snack: SnackState = SnackState()) = PageView(
        context = app,
        coroutineScope = viewScope,
        pageDataManager = data.pageDataManager,
        pageLeases = pageLeases,
        appRepository = data.appRepository,
        initialPageId = pageId,
        viewWidth = 400,
        viewHeight = 600,
        snackManager = snack,
        onPageShown = {},
    )

    // Scroll and zoom steps run on the main thread, as in the editor.
    private suspend fun onMain(step: suspend () -> Unit) = withContext(Dispatchers.Main) { step() }

    // What the view showed when it last left each page: its screen and viewport.
    private val leftScreens = HashMap<String, Pair<Bitmap, PageViewport>>()

    // Strokes all down [pageId], so whatever part of it a screen shows has some.
    private suspend fun drawDownThePage(pageId: String) {
        data.db.strokeDao().create((0 until 30).map { k -> testStroke(pageId, x = 150f + k % 5 * 40, y = 100f * k) })
    }

    private fun PageView.screen(): Pair<Bitmap, PageViewport> =
        windowedBitmap.copy(Bitmap.Config.ARGB_8888, false) to viewport.value

    // Waits until the view shows [pageId], drawn at its zoom, and draws it whole once it has loaded,
    // as the editor does. A loaded page left is kept for its next showing and its preview.
    private suspend fun PageView.showAndWait(pageId: String) {
        val left = currentPageId
        val leftScreen = screen()
        val leaving = left != pageId && isTransformationAllowed &&
            data.pageDataManager.validatePageDataLoaded(left)
        changePage(PageRequest.to(pageId))
        assertTrue(waitForCondition(5000) { currentPageId == pageId && isTransformationAllowed })
        if (leaving) {
            leftScreens[left] = leftScreen
            assertTrue("$left kept", waitForCondition(5000) { data.pageDataManager.peekCachedBitmap(left) != null })
        }
        assertKeptScreensUnchanged()
        val scale = FloatArray(9).also { windowedCanvas.matrix.getValues(it) }[Matrix.MSCALE_X]
        assertEquals("canvas scale of $pageId", zoom, scale, 0f)
        assertTrue(waitForCondition(5000) { data.pageDataManager.validatePageDataLoaded(pageId) })
        onMain { drawAreaScreenCoordinates(Rect(0, 0, viewWidth, viewHeight)) }
    }

    // Closes the view, which keeps the page it shows as it was.
    private fun PageView.disposeAndKeep() {
        val shown = currentPageId
        val shownScreen = screen()
        disposeOldPage()
        leftScreens[shown] = shownScreen
    }

    // A bitmap kept for a page shows the page as the view left it, at the viewport it was left at:
    // drawing since, on that page or another, never changes it.
    private fun assertKeptScreensUnchanged() {
        for ((pageId, left) in leftScreens) {
            val (kept, keptViewport) = data.pageDataManager.peekCachedBitmap(pageId) ?: continue
            assertEquals("viewport kept for $pageId", left.second, keptViewport)
            assertTrue("screen kept for $pageId", kept.sameAs(left.first))
        }
    }

    @Test(timeout = 60000)
    fun eachPageKeepsItsOwnViewport_andItsScrollOutlivesTheView() = runBlocking {
        val pages = seedPages(4)
        for (pageId in pages) drawDownThePage(pageId)
        val view = createPageView(pages[0])
        val left = HashMap<String, PageViewport>()
        for ((i, pageId) in pages.withIndex()) {
            view.showAndWait(pageId)
            assertEquals("first show of $pageId", 1f, view.zoom)
            onMain { view.moveViewBy(pageId, Offset(30f * (i + 1), 200.4f * (i + 1))) }
            if (i % 2 == 0) {
                onMain { view.pinchAndSettle(pageId, 0.75f) }
                assertNotEquals("zoom of $pageId", 1f, view.zoom)
            }
            assertKeptScreensUnchanged()
            left[pageId] = view.viewport.value
        }
        assertEquals("every page has its own viewport", pages.size, left.values.toSet().size)

        for (pageId in listOf(pages[0], pages[2], pages[1], pages[3], pages[0])) {
            view.showAndWait(pageId)
            assertEquals(pageId, left[pageId], view.viewport.value)
            // Drawing on a page shown again, while its preview may still be being saved. Two
            // scrolls, as each reuses the screen buffer of the one before.
            repeat(2) { onMain { view.moveViewBy(pageId, Offset(0f, 50f)) } }
            assertKeptScreensUnchanged()
            left[pageId] = view.viewport.value
        }

        view.disposeAndKeep()
        assertEquals(AppResult.Success(Unit), data.pageSaver.saveAll())
        for (pageId in pages) {
            val stored = data.db.pageDao().getById(pageId)!!
            assertEquals(
                "saved scroll y of $pageId",
                left.getValue(pageId).scroll.y.roundToInt(),
                stored.positionY,
            )
            assertEquals(
                "saved scroll x of $pageId",
                left.getValue(pageId).scroll.x.roundToInt(),
                stored.positionX,
            )
        }

        // The scroll outlives the view on both axes; the zoom does not, so a reopened page comes
        // back unzoomed at the scroll its pages were left at.
        val reopened = createPageView(pages[0])
        for (pageId in pages) {
            reopened.showAndWait(pageId)
            val saved = left.getValue(pageId).scroll
            val savedX = saved.x.roundToInt().toFloat()
            val savedY = saved.y.roundToInt().toFloat()
            assertEquals(
                "reopened $pageId",
                PageViewport(scroll = Offset(savedX, savedY)),
                reopened.viewport.value,
            )
        }
        reopened.disposeOldPage()
    }

    @Test(timeout = 30000)
    fun stepRunningWhileThePageChanges_changesNoPage() = runBlocking {
        // Both pages start at the top, unzoomed, so their viewports are equal.
        val (first, second) = seedPages(2)
        val snack = SnackState()
        val view = createPageView(first, snack)
        view.showAndWait(first)

        // Holding the drawing lock keeps the zoom step waiting until the page has changed.
        val step = try {
            CanvasEventBus.drawingInProgress.lock()
            val step = viewScope.launch(Dispatchers.Main) { view.pinchAndSettle(first, 0.75f) }
            assertTrue("the step waits for drawing", waitForCondition(5000) {
                snack.activeSnacks.value.any { it.text?.startsWith("Waiting for drawing") == true }
            })
            view.showAndWait(second)
            step
        } finally {
            if (CanvasEventBus.drawingInProgress.isLocked) CanvasEventBus.drawingInProgress.unlock()
        }
        withTimeout(5000) { step.join() }

        assertEquals(PageViewport(), view.viewport.value)
        view.showAndWait(first)
        assertEquals(PageViewport(), view.viewport.value)

        // A step for a page that is not shown changes nothing.
        val bitmap = view.windowedBitmap
        onMain { view.moveViewBy(second, Offset(0f, 100f)) }
        assertEquals(PageViewport(), view.viewport.value)
        assertSame(bitmap, view.windowedBitmap)
        view.disposeOldPage()
    }

    /** A zoom that needs the page's PDF rendered wider waits for it, so the page is drawn once. */
    @Test(timeout = 30000)
    fun zoom_waitsForItsBackground() = runBlocking {
        var colour = Color.RED
        val (pageId, view) = showBackground("zoomed.pdf", BackgroundType.Pdf(0)) { solid(colour) }
        // Both zooms need a wider render. A busy device may take longer than a zoom waits, so one
        // drawn with its own is enough.
        assertTrue(listOf(Color.BLUE, Color.GREEN).any {
            colour = it
            onMain { view.pinchAndSettle(pageId, 1.3f) }
            view.windowedBitmap[200, 300] == it
        })
    }

    /** Gestures that wait together, behind a slow step, don't wait for each other's backgrounds. A pause after them may. */
    @Test(timeout = 30000)
    fun gesturesQueuedBehindZooms_doNotWaitForTheirBackgrounds() = runBlocking {
        val (_, view) = showBackground("queued.pdf", BackgroundType.Pdf(0)) { solid(Color.RED) }
        val viewModel = createEditorViewModelForTest(app, data.db, data.pageDataManager)
        val tower = EditorControlTower(viewScope, view, History(view, data.appEventBus), viewModel, ClipboardStore)
        val rendered = holdRenders()
        try {
            CanvasEventBus.drawingInProgress.lock() // the slow step
            onMain {
                tower.registerObservers()
                repeat(5) {
                    val pinch = tower.beginTransform()
                    tower.requestTransform(pinch, Offset.Zero, 1.1f, Offset.Zero)
                    tower.settleTransform(pinch)
                }
                tower.requestScroll(Offset(0f, -100f))
                tower.requestTransform(tower.beginTransform(), Offset.Zero, 1.1f, Offset.Zero) // a pinch that goes on
            }
            CanvasEventBus.drawingInProgress.unlock()
            // Each of the zooms before would wait 200 ms.
            assertTrue("waited", waitForCondition(600) { view.zoom > 1.1f.pow(5.5f) })
            onMain {
                assertTrue("scrolled", view.scroll.y > 0f)
                assertFalse("input waits", view.isInputWaiting)
            }
        } finally {
            if (CanvasEventBus.drawingInProgress.isLocked) CanvasEventBus.drawingInProgress.unlock()
            rendered.complete(Unit)
        }
    }

    /**
     * A pause in a zoom draws the page with the background there is, to be drawn again once a wider one is ready. Let go
     * meanwhile, the zoom waits for the one it needs: the page is drawn again only if that is late too.
     */
    @Test(timeout = 30000)
    fun backgroundReadyAfterAPauseInAZoom_redrawsThePageOnce() = runBlocking {
        for (isLate in listOf(false, true)) {
            val (pageId, view) = showBackground("paused-$isLate.pdf", BackgroundType.Pdf(0)) { solid(Color.RED) }
            val begun = AtomicInteger()
            // The pause asks for the first, the zoom for the second: that one is ready at once, or only after the draw.
            val rendered = holdRenders { if (begun.incrementAndGet() == 2 && !isLate) it.complete(Unit) }
            val redraws = AtomicInteger()
            val counting = viewScope.launch(Dispatchers.Main) {
                CanvasEventBus.forceUpdate.collect { redraws.incrementAndGet() }
            }
            try {
                val step = listOf(ScreenTransform(scaleFactor = 1.3f))
                onMain {
                    view.previewTransform(pageId, step)
                    view.prepareRefine(pageId)
                    assertTrue(view.refinePreview(pageId))
                }
                assertTrue("the pause asks for one", waitForCondition(5000) { begun.get() == 1 })
                onMain { view.settleTransform(pageId, step, snapPivotPx = null) }
                assertEquals("drawn, late: $isLate", if (isLate) Color.RED else Color.BLUE, view.windowedBitmap[200, 300])
                rendered.complete(Unit)
                if (isLate) assertTrue("redrawn with it", waitForCondition(5000) { redraws.get() == 1 })
                assertFalse("redrawn too often, late: $isLate", waitForCondition(500) { redraws.get() > if (isLate) 1 else 0 })
            } finally {
                rendered.complete(Unit)
                counting.cancel()
            }
            view.disposeOldPage()
        }
    }

    /** Holds the renders of files that begin from now on, until the result is completed. Each calls [onBegin] with it. */
    private fun holdRenders(onBegin: (CompletableDeferred<Unit>) -> Unit = {}): CompletableDeferred<Unit> {
        val rendered = CompletableDeferred<Unit>()
        CachedBackground.read = { _, _, _ ->
            onBegin(rendered)
            runBlocking { rendered.await() }
            solid(Color.BLUE)
        }
        return rendered
    }

    /** The page left keeps the screen rendered last, not the zoom's preview. */
    @Test(timeout = 30000)
    fun zoomWaitingWhileThePageChanges_isDropped() = runBlocking {
        val (pageId, view) = showBackground("zoomed.pdf", BackgroundType.Pdf(0)) { solid(Color.RED) }
        val (other) = seedPages(1)
        val (screen, viewport) = view.screen()
        assertDropped({ view.pinchAndSettle(pageId, 1.3f) }) {
            view.changePage(PageRequest.to(other))
            assertTrue(waitForCondition(5000) { view.currentPageId == other })
        }
        assertEquals(PageViewport(), view.viewport.value)
        val (kept, keptViewport) = data.pageDataManager.peekCachedBitmap(pageId)!!
        assertEquals(viewport, keptViewport)
        assertTrue("kept as rendered", kept.sameAs(screen))
    }

    /** Another height keeps the fit, so the viewport is the same before and after it. */
    @Test(timeout = 30000)
    fun zoomWaitingWhileTheViewIsResized_isDropped() = runBlocking {
        val (pageId, view) = showBackground("zoomed.pdf", BackgroundType.Pdf(0)) { solid(Color.RED) }
        val zoomIn = listOf(ScreenTransform(scaleFactor = 1.3f))
        assertDropped({ view.settleTransform(pageId, zoomIn, snapPivotPx = null) }) {
            onMain { view.updateDimensions(400, 700) }
        }
        assertEquals(PageViewport(), view.viewport.value)
    }

    /** Checks that [change] ends [zoom], which can't draw: the drawing lock is held from its render of the PDF on. */
    private suspend fun assertDropped(zoom: suspend () -> Unit, change: suspend () -> Unit) {
        CachedBackground.read = { _, _, _ ->
            CanvasEventBus.drawingInProgress.tryLock()
            solid(Color.BLACK)
        }
        try {
            val zooming = viewScope.launch(Dispatchers.Main) { zoom() }
            assertTrue(waitForCondition(5000) { CanvasEventBus.drawingInProgress.isLocked })
            change()
            assertNotNull("still waiting", withTimeoutOrNull(2000) { zooming.join() })
        } finally {
            if (CanvasEventBus.drawingInProgress.isLocked) CanvasEventBus.drawingInProgress.unlock()
        }
    }

    /** An image has all its pixels at any zoom. */
    @Test(timeout = 30000)
    fun zoom_readsNoImageBackgroundAgain() = runBlocking {
        val reads = AtomicInteger()
        val (pageId, view) = showBackground("zoomed.png", BackgroundType.Image) {
            reads.incrementAndGet()
            solid(Color.RED)
        }
        onMain { view.pinchAndSettle(pageId, 1.3f) }
        assertEquals(1, reads.get())
    }

    /** A new page shown with [file] as its background, which [read] gives the bitmaps of. */
    private suspend fun showBackground(file: String, type: BackgroundType, read: () -> Bitmap): Pair<String, PageView> {
        CachedBackground.read = { _, _, _ -> read() }
        val page = Page(background = File(app.cacheDir, file).path, backgroundType = type.key)
        data.db.pageDao().create(page)
        return page.id to createPageView(page.id).apply { showAndWait(page.id) }
    }

    private fun solid(colour: Int) = createBitmap(20, 20).apply { eraseColor(colour) }

    @Test(timeout = 30000)
    fun stepRunningWhileTheViewIsDisposed_changesNothing() = runBlocking {
        val (pageId) = seedPages(1)
        val snack = SnackState()
        val view = createPageView(pageId, snack)
        view.showAndWait(pageId)
        val bitmap = view.windowedBitmap

        // Holding the drawing lock keeps the scroll step waiting until the view is disposed.
        val step = try {
            CanvasEventBus.drawingInProgress.lock()
            val step = viewScope.launch(Dispatchers.Main) { view.moveViewBy(pageId, Offset(0f, 100f)) }
            assertTrue("the step waits for drawing", waitForCondition(5000) {
                snack.activeSnacks.value.any { it.text?.startsWith("Waiting for drawing") == true }
            })
            view.disposeOldPage()
            step
        } finally {
            if (CanvasEventBus.drawingInProgress.isLocked) CanvasEventBus.drawingInProgress.unlock()
        }
        withTimeout(5000) { step.join() }

        assertEquals(PageViewport(), view.viewport.value)
        assertSame(bitmap, view.windowedBitmap)
        assertEquals(AppResult.Success(Unit), data.pageSaver.saveAll())
        assertEquals(0, data.db.pageDao().getById(pageId)!!.positionY)
    }

    @Test(timeout = 30000)
    fun gestureBeforeThePageIsShown_changesNothing() = runBlocking {
        val (pageId) = seedPages(1)
        data.db.pageDao().updatePosition(pageId, positionX = 0, positionY = 300)
        val mayRead = CompletableDeferred<Unit>()
        data.beforePageRecordRead = { mayRead.await() }
        val view = createPageView(pageId)

        assertFalse(view.isTransformationAllowed)
        onMain { view.moveViewBy(pageId, Offset(0f, 500f)) }
        onMain { view.pinchAndSettle(pageId, 0.75f) }
        mayRead.complete(Unit)
        assertTrue(waitForCondition(5000) { view.isTransformationAllowed })

        assertEquals(PageViewport(scroll = Offset(0f, 300f)), view.viewport.value)
        view.disposeOldPage()
        assertEquals(AppResult.Success(Unit), data.pageSaver.saveAll())
        assertEquals(300, data.db.pageDao().getById(pageId)!!.positionY)
    }

    @Test(timeout = 30000)
    fun contentHeightCoversEveryStrokeAndImage_afterAnyEdit() = runBlocking {
        val (pageId) = seedPages(1)
        // Stored below the first screen, so the page is taller than the height shown before it loads.
        data.db.strokeDao().create(testStroke(pageId, y = (SCREEN_HEIGHT + 500).toFloat()))
        data.db.ImageDao().create(testImage(pageId, y = SCREEN_HEIGHT + 1000))
        val view = createPageView(pageId)
        assertTrue(waitForCondition(5000) { view.isTransformationAllowed })
        fun expected(): Int {
            val bottom = max(
                view.strokes.maxOfOrNull { it.bottom.toInt() } ?: 0,
                view.images.maxOfOrNull { it.y + it.height } ?: 0,
            )
            return max(bottom + 50, SCREEN_HEIGHT)
        }
        // The stored strokes and images are loaded and measured before any edit.
        assertTrue(waitForCondition(5000) {
            view.strokes.size == 6 && view.images.size == 1 &&
                view.contentHeight.value == expected()
        })
        assertTrue(view.contentHeight.value > SCREEN_HEIGHT)

        val low = SCREEN_HEIGHT + 2000
        val stroke = testStroke(pageId, y = low.toFloat())
        val image = testImage(pageId, x = 10, y = low + 500)
        val edits: List<Pair<String, () -> Unit>> = listOf(
            "add stroke" to { view.addStrokes(listOf(stroke)) },
            "add image" to { view.addImage(image) },
            "move image down" to { view.updateImages(listOf(image.copy(y = low + 1500))) },
            "move stroke down" to { view.updateStrokes(listOf(stroke.movedDown(3000f))) },
            "remove stroke" to { view.removeStrokes(listOf(stroke.id)) },
            "remove image" to { view.removeImages(listOf(image.id)) },
        )
        for ((name, edit) in edits) {
            edit()
            assertEquals(name, expected(), view.contentHeight.value)
        }
        view.disposeOldPage()
    }
}
