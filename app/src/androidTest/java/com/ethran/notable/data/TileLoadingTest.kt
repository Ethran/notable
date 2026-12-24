package com.ethran.notable.data

import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.data.tiles.TileOptimizer
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.movedDown
import com.ethran.notable.testing.testStroke
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
}
