package com.ethran.notable.data

import android.app.Application
import android.content.ComponentCallbacks2
import android.graphics.BitmapFactory
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.data.tiles.TileOptimizer
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.editor.PageRequest
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.SelectionController
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.utils.cleanAllStrokes
import com.ethran.notable.editor.utils.selectBetweenPageCuts
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.createEditorViewModelForTest
import com.ethran.notable.testing.movedDown
import com.ethran.notable.testing.testStroke
import com.ethran.notable.testing.waitForCondition
import com.ethran.notable.ui.SnackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * A tiled page loads the strokes around what the view shows, loads more as the view moves and
 * drops what it leaves far behind, but never a stroke edited since it loaded. Where strokes are
 * not loaded, a preview of their tile stands in, unless strokes left the tile since it was tiled.
 */
@RunWith(AndroidJUnit4::class)
class TileLoadingTest {

    private lateinit var data: PageDataTestHarness
    private val pageDataManager get() = data.pageDataManager
    private val sheet = SheetSize(1000, 1400)
    private val sheets = 10
    private val strokesPerSheet = 20

    @Before
    fun setUp() {
        data = PageDataTestHarness(ApplicationProvider.getApplicationContext())
    }

    @After
    fun tearDown() {
        data.close()
    }

    /** A page with [strokesPerSheet] strokes in each of [sheets] sheet heights, so one tile each. */
    private suspend fun seedTallPage(tiled: Boolean = true): String {
        val page = Page(sheet = sheet)
        data.db.pageDao().create(page)
        val strokes = (0 until sheets).flatMap { index ->
            (0 until strokesPerSheet).map { i -> testStroke(page.id, x = 100f + i * 30f, y = index * 1400f + 100f + i * 40f) }
        }
        data.db.strokeDao().create(strokes)
        if (tiled) TileOptimizer(data.db, data.tilePreviews).optimize(listOf(page.id))
        return page.id
    }

    private fun sheetArea(index: Int) = Rect(0, index * 1400, 1000, (index + 1) * 1400)

    private fun loadedSheets(pageId: String): Set<Int> =
        pageDataManager.getStrokes(pageId).mapTo(sortedSetOf()) { (it.top / 1400).toInt() }

    private suspend fun showAndWait(pageId: String, sheet: Int) = coroutineScope {
        val loaded = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(5.seconds) { pageDataManager.tilesLoaded.first { it.pageId == pageId && sheet in loadedSheets(pageId) } }
        }
        pageDataManager.showArea(pageId, sheetArea(sheet))
        loaded.await()
    }

    @Test(timeout = 30000)
    fun aTiledPageLoadsOnlyAroundWhatIsShown() = runBlocking {
        val pageId = seedTallPage()
        pageDataManager.requestPageLoadJoin(pageId, sheetArea(0))

        assertEquals(setOf(0, 1), loadedSheets(pageId))
        val record = data.appRepository.pageRepository.getById(pageId)!!
        assertNull("a page loaded in part is not its saved content", pageDataManager.savedContent(record))
        assertTrue("the content height counts tiles not loaded", pageDataManager.contentHeight(pageId) > 9 * 1400)
    }

    @Test(timeout = 30000)
    fun movingTheViewLoadsTilesAndDropsFarOnes() = runBlocking {
        val pageId = seedTallPage()
        pageDataManager.requestPageLoadJoin(pageId, sheetArea(0))

        showAndWait(pageId, 5)

        assertEquals(setOf(4, 5, 6), loadedSheets(pageId))
    }

    @Test(timeout = 30000)
    fun aStrokeEditedSinceItLoadedIsNotDropped() = runBlocking {
        val pageId = seedTallPage()
        pageDataManager.requestPageLoadJoin(pageId, sheetArea(0))
        val edited = pageDataManager.getStrokes(pageId).first { it.top < 1400 }.movedDown(10f)
        pageDataManager.updateStrokes(pageId, listOf(edited))

        showAndWait(pageId, 5)

        assertNotNull(pageDataManager.getStrokes(pageId).find { it.id == edited.id })
        assertEquals(setOf(0, 4, 5, 6), loadedSheets(pageId))
    }

    @Test(timeout = 30000)
    fun theWholePageLoadsForAnEditThatNeedsIt() = runBlocking {
        val pageId = seedTallPage()
        pageDataManager.requestPageLoadJoin(pageId, sheetArea(0))

        val count = pageDataManager.withWholePage(pageId) { pageDataManager.getStrokes(pageId).size }

        assertEquals(sheets * strokesPerSheet, count)
    }

    @Test(timeout = 30000)
    fun aSavedStrokeLeavesItsTile() = runBlocking {
        val pageId = seedTallPage()
        pageDataManager.requestPageLoadJoin(pageId, sheetArea(0))
        val moved = pageDataManager.getStrokes(pageId).first().movedDown(10f)
        pageDataManager.updateStrokes(pageId, listOf(moved))

        data.pageSaver.saveAll()

        val footprints = data.db.tileDao().strokeFootprints(pageId)
        assertNull(footprints.single { it.id == moved.id }.tileId)
        assertEquals(sheets * strokesPerSheet - 1, footprints.count { it.tileId != null })
    }

    @Test(timeout = 30000)
    fun aPageWithoutTilesLoadsWhole() = runBlocking {
        val pageId = seedTallPage(tiled = false)
        pageDataManager.requestPageLoadJoin(pageId, sheetArea(0))

        assertEquals((0 until sheets).toSet(), loadedSheets(pageId))
    }

    @Test(timeout = 30000)
    fun aTileNotLoadedIsDrawnFromItsPreview() = runBlocking {
        val pageId = seedTallPage()
        pageDataManager.requestPageLoadJoin(pageId, sheetArea(0))

        val previews = withTimeout(10.seconds) {
            var shown = pageDataManager.tilePreviews(pageId, sheetArea(3))
            while (shown.isEmpty()) {
                delay(20)
                shown = pageDataManager.tilePreviews(pageId, sheetArea(3))
            }
            shown
        }

        val preview = previews.single()
        assertTrue("${preview.area} outside sheet 3", Rect(sheetArea(3)).apply { inset(-2, -2) }.contains(preview.area))
        assertTrue(preview.bitmap.width < preview.area.width())
        assertTrue("loaded tiles have no preview", pageDataManager.tilePreviews(pageId, sheetArea(0)).isEmpty())
    }

    @Test(timeout = 30000)
    fun aTileAStrokeLeftLoadsInsteadOfItsPreview() = runBlocking {
        val pageId = seedTallPage()
        val saved = data.db.tileDao().strokeFootprints(pageId).first { it.top >= 3 * 1400 && it.top < 4 * 1400 }
        data.db.strokeDao().untile(listOf(saved.id))

        pageDataManager.requestPageLoadJoin(pageId, sheetArea(0))

        assertEquals(setOf(0, 1, 3), loadedSheets(pageId))
        assertTrue(pageDataManager.tilePreviews(pageId, sheetArea(3)).isEmpty())
    }

    private suspend fun withShownPageView(pageId: String, block: suspend (CoroutineScope, PageView) -> Unit) {
        val viewScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val view = PageView(
            context = ApplicationProvider.getApplicationContext<Application>(),
            coroutineScope = viewScope,
            pageDataManager = pageDataManager,
            pageLeases = PageLeases(pageDataManager),
            appRepository = data.appRepository,
            initialPageId = pageId,
            viewWidth = sheet.width,
            viewHeight = sheet.height,
            snackManager = SnackState(),
            onPageShown = {},
        )
        try {
            view.changePage(PageRequest.to(pageId))
            assertTrue(waitForCondition(5000) {
                view.currentPageId == pageId && view.isTransformationAllowed &&
                    pageDataManager.validatePageDataLoaded(pageId)
            })
            block(viewScope, view)
        } finally {
            withContext(Dispatchers.Main) { view.disposeOldPage() }
            viewScope.cancel()
        }
    }

    @Test(timeout = 30000)
    fun clearingATiledPageRemovesStrokesInUnloadedTiles() = runBlocking {
        val pageId = seedTallPage()
        withShownPageView(pageId) { _, view ->
            assertEquals(setOf(0, 1), loadedSheets(pageId))
            val history = History(view, data.appEventBus)

            val cleared = withContext(Dispatchers.Main) { cleanAllStrokes(view, history) }

            assertNotNull(cleared)
            assertTrue(pageDataManager.getStrokes(pageId).isEmpty())
            data.pageSaver.saveAll()
            assertTrue(data.db.tileDao().strokeFootprints(pageId).isEmpty())
        }
    }

    @Test(timeout = 30000)
    fun twoPageCutsAcrossUnloadedTilesSelectEveryStrokeBetweenThem() = runBlocking {
        val pageId = seedTallPage()
        withShownPageView(pageId) { viewScope, view ->
            assertEquals(setOf(0, 1), loadedSheets(pageId))
            val viewModel = createEditorViewModelForTest(view.context, data.db, pageDataManager)
            val selection = SelectionController(viewScope, view, History(view, data.appEventBus), viewModel, ClipboardStore)
            val firstCut = listOf(SimplePointF(0f, 50f), SimplePointF(sheet.width.toFloat(), 50f))
            val secondCut = listOf(SimplePointF(0f, 9f * sheet.height - 50f), SimplePointF(sheet.width.toFloat(), 9f * sheet.height - 50f))

            try {
                selectBetweenPageCuts(viewScope, view, selection, firstCut, secondCut).join()

                val selected = selection.state.selection?.strokes.orEmpty()
                assertEquals(9 * strokesPerSheet, selected.size)
                assertEquals((0..8).toSet(), selected.mapTo(sortedSetOf()) { (it.top / sheet.height).toInt() })
            } finally {
                withContext(Dispatchers.Main) { selection.state.reset() }
            }
        }
    }

    @Test(timeout = 30000)
    fun zoomingOutToOverviewDropsStrokeTilesAndUsesPreviews() = runBlocking {
        val pageId = seedTallPage()
        pageDataManager.requestPageLoadJoin(pageId, sheetArea(0), zoom = 1f)
        assertEquals(setOf(0, 1), loadedSheets(pageId))

        // Zooming out to overview (0.25x) drops non-dirty stroke tiles and does not load more.
        val overviewArea = Rect(0, 0, sheet.width * 4, sheet.height * 4)
        pageDataManager.showArea(pageId, overviewArea, zoom = 0.25f)
        delay(200)

        assertTrue("overview mode should hold no non-dirty stroke tiles", loadedSheets(pageId).isEmpty())
        val previews = withTimeout(10.seconds) {
            var shown = pageDataManager.tilePreviews(pageId, sheetArea(0))
            while (shown.isEmpty()) {
                delay(20)
                shown = pageDataManager.tilePreviews(pageId, sheetArea(0))
            }
            shown
        }
        assertEquals(1, previews.size)
    }

    @Test(timeout = 30000)
    fun rapidShowAreaCallsCoalesceToTheSettledPosition() = runBlocking {
        val pageId = seedTallPage()
        pageDataManager.requestPageLoadJoin(pageId, sheetArea(0), zoom = 1f)

        // Rapid jumps skip sheet 3 and settle on sheet 8.
        val settled = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(5.seconds) { pageDataManager.tilesLoaded.first { it.pageId == pageId && 8 in loadedSheets(pageId) } }
        }
        pageDataManager.showArea(pageId, sheetArea(3), zoom = 1f)
        pageDataManager.showArea(pageId, sheetArea(8), zoom = 1f)
        settled.await()

        assertEquals(setOf(7, 8, 9), loadedSheets(pageId))
    }

    @Test(timeout = 30000)
    fun immediateShowAreaJumpDoesNotResurrectDroppedTiles() = runBlocking {
        val pageId = seedTallPage()
        pageDataManager.requestPageLoadJoin(pageId, sheetArea(0), zoom = 1f)

        val settled = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(5.seconds) { pageDataManager.tilesLoaded.first { it.pageId == pageId && 8 in loadedSheets(pageId) } }
        }
        // Start an immediate read at sheet 2, then immediately jump far away to sheet 8.
        pageDataManager.showArea(pageId, sheetArea(2), zoom = 1f, immediate = true)
        pageDataManager.showArea(pageId, sheetArea(8), zoom = 1f, immediate = true)
        settled.await()
        delay(200)

        assertEquals(setOf(7, 8, 9), loadedSheets(pageId))
    }

    @Test(timeout = 30000)
    fun withWholePageAndConcurrentShowAreaAfterRetileLoadsEveryStroke() = runBlocking {
        val pageId = seedTallPage()
        pageDataManager.requestPageLoadJoin(pageId, sheetArea(0), zoom = 1f)

        // Retile the page in Room while it is open in PageDataManager.
        val lastStroke = data.db.tileDao().strokeFootprints(pageId).last()
        data.db.strokeDao().untile(listOf(lastStroke.id))
        TileOptimizer(data.db, data.tilePreviews).optimize(listOf(pageId))

        pageDataManager.showArea(pageId, sheetArea(4), zoom = 1f, immediate = true)
        val total = pageDataManager.withWholePage(pageId) { pageDataManager.getStrokes(pageId).size }

        assertEquals(sheets * strokesPerSheet, total)
    }

    @Test(timeout = 30000)
    fun concurrentRefreshAndRequestProduceValidPreviews() = runBlocking {
        val pageId = seedTallPage()
        val tiles = data.db.tileDao().tilesOf(pageId)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val dir = File(File(context.cacheDir, "tiles"), pageId)
        dir.deleteRecursively()

        val previews = com.ethran.notable.io.TilePreviews(context, data.db)
        val ready = CountDownLatch(tiles.size)
        // Race refresh against on-demand requests across every tile of the page.
        previews.refresh(pageId)
        previews.refresh(pageId)
        tiles.forEach { tile -> previews.request(pageId, tile.id) { ready.countDown() } }

        assertTrue("all previews should become ready", ready.await(15, TimeUnit.SECONDS))
        for (tile in tiles) {
            assertNotNull("preview cached for ${tile.id}", previews.cached(tile.id))
            val file = File(dir, "${tile.id}.png")
            assertTrue("preview file exists for ${tile.id}", file.exists())
            assertNotNull("preview PNG is valid for ${tile.id}", BitmapFactory.decodeFile(file.path))
        }
        assertTrue(
            "no leftover temp files",
            dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") }
        )
    }

    @Test(timeout = 30000)
    fun loadingMoreTilesEvictsOlderUnpinnedPagesWhenOverBudget() = runBlocking {
        val olderPage = seedTallPage()
        val activePage = seedTallPage()
        pageDataManager.requestPageLoadJoin(olderPage, sheetArea(0), zoom = 1f)
        pageDataManager.requestPageLoadJoin(activePage, sheetArea(0), zoom = 1f)
        assertTrue(pageDataManager.validatePageDataLoaded(olderPage))

        // Tighten the budget below both pages' combined resident size, then load another tile on activePage.
        pageDataManager.budget = CacheBudget({ 1024L }, fraction = 1.0, reserveBytes = 0L)
        showAndWait(activePage, 5)

        assertTrue("active page stays resident", pageDataManager.validatePageDataLoaded(activePage))
        assertTrue("older unpinned page is evicted to honor budget", !pageDataManager.validatePageDataLoaded(olderPage))
    }

    @Test(timeout = 30000)
    fun memoryTrimClearsTilePreviewCache() = runBlocking {
        val pageId = seedTallPage()
        pageDataManager.requestPageLoadJoin(pageId, sheetArea(0), zoom = 1f)
        val previewTileId = data.db.tileDao().tilesOf(pageId).first { it.top >= 3 * 1400 }.id
        withTimeout(10.seconds) {
            while (data.tilePreviews.cached(previewTileId) == null) {
                pageDataManager.tilePreviews(pageId, sheetArea(3))
                delay(20)
            }
        }
        assertNotNull(data.tilePreviews.cached(previewTileId))

        val context = ApplicationProvider.getApplicationContext<Application>()
        val callbacks = pageDataManager.registerComponentCallbacks(context)
        try {
            callbacks.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertNull("preview cache should clear on UI hidden", data.tilePreviews.cached(previewTileId))
        } finally {
            context.unregisterComponentCallbacks(callbacks)
        }
    }

    @Test(timeout = 30000)
    fun fastScrollingLookAheadPrewarmsUpcomingPreviews() = runBlocking {
        val pageId = seedTallPage()
        pageDataManager.requestPageLoadJoin(pageId, sheetArea(0), zoom = 1f)
        data.tilePreviews.clearCache()

        // Simulate fast downward scroll from sheet 0 -> sheet 3 -> sheet 6 (~30 ms apart).
        pageDataManager.showArea(pageId, sheetArea(0), zoom = 1f)
        delay(30)
        pageDataManager.showArea(pageId, sheetArea(3), zoom = 1f)
        delay(30)
        pageDataManager.showArea(pageId, sheetArea(6), zoom = 1f)

        // Sheet 8 (2 screens ahead of sheet 6, beyond stationary wantedBounds) should be pre-warmed at 1/4x.
        val aheadTileId = data.db.tileDao().tilesOf(pageId).first { it.top >= 8 * 1400 && it.top < 9 * 1400 }.id
        withTimeout(10.seconds) {
            while (!data.tilePreviews.hasFullPreview(aheadTileId)) delay(20)
        }
        assertTrue("upcoming tile ahead of fast downward scroll should be prefetched at 1/4x", data.tilePreviews.hasFullPreview(aheadTileId))
    }

    @Test(timeout = 30000)
    fun openingATiledPageGeneratesMissingPreviewsAndWarmsScrubCache() = runBlocking {
        val pageId = seedTallPage()
        val context = ApplicationProvider.getApplicationContext<Application>()
        val pageDir = File(File(context.cacheDir, "tiles"), pageId)
        pageDir.deleteRecursively()
        data.tilePreviews.clearCache()

        // Open at sheet 0 only; never scroll to sheet 9.
        pageDataManager.requestPageLoadJoin(pageId, sheetArea(0), zoom = 1f)
        val farTileId = data.db.tileDao().tilesOf(pageId).first { it.top >= 9 * 1400 }.id
        val farFile = File(pageDir, "$farTileId.png")

        withTimeout(15.seconds) {
            while (!farFile.exists() || data.tilePreviews.cached(farTileId) == null) delay(20)
        }
        assertTrue("missing preview PNG should be generated on page open", farFile.exists())
        val warmBitmap = data.tilePreviews.cached(farTileId)
        assertNotNull("far tile should be warm in 1/8x scrub cache on page open", warmBitmap)
        assertTrue("scrub cache should hold 1/8x preview, not full 1/4x", !data.tilePreviews.hasFullPreview(farTileId))

        // Re-opening after cache clear warms from disk into scrubCache without regenerating.
        data.tilePreviews.clearCache()
        assertNull(data.tilePreviews.cached(farTileId))
        pageDataManager.showArea(pageId, sheetArea(0), zoom = 1f, immediate = true)
        withTimeout(10.seconds) {
            while (data.tilePreviews.cached(farTileId) == null) delay(20)
        }
        assertNotNull("disk PNG should re-warm into scrub cache on reopen", data.tilePreviews.cached(farTileId))
    }
}
