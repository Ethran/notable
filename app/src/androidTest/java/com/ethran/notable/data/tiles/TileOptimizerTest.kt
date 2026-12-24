package com.ethran.notable.data.tiles

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.movedDown
import com.ethran.notable.testing.testStroke
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The pass skips a page as it left it, and only such a page: one changed since is tiled again. */
@RunWith(AndroidJUnit4::class)
class TileOptimizerTest {

    private lateinit var data: PageDataTestHarness
    private val optimizer by lazy { TileOptimizer(data.db, data.tilePreviews) }
    private val sheet = SheetSize(1000, 1400)

    @Before
    fun setUp() {
        data = PageDataTestHarness(ApplicationProvider.getApplicationContext())
    }

    @After
    fun tearDown() {
        data.close()
    }

    private suspend fun tiledPage(): Page {
        val page = Page(sheet = sheet)
        data.db.pageDao().create(page)
        val strokes = (0 until 3).flatMap { index ->
            (0 until 10).map { i -> testStroke(page.id, x = 100f + i * 30f, y = index * 1400f + 100f + i * 40f) }
        }
        data.db.strokeDao().create(strokes)
        optimize(page.id)
        return page
    }

    private suspend fun optimize(pageId: String): TilePlan = optimizer.optimize(listOf(pageId)).getValue(pageId).getOrThrow()!!

    private suspend fun allTiled(pageId: String) = data.db.tileDao().strokeFootprints(pageId).all { it.tileId != null }

    @Test(timeout = 30000)
    fun aStrokeSavedAgainIsTiledAgain() = runBlocking {
        val page = tiledPage()
        val stroke = data.db.tileDao().strokesOf(data.db.tileDao().tilesOf(page.id).map { it.id }).first().stroke
        data.appRepository.strokeRepository.upsert(listOf(stroke.movedDown(10f)))

        val plan = optimize(page.id)

        assertTrue(stroke.id in plan.assignments)
        assertTrue(allTiled(page.id))
    }

    @Test(timeout = 30000)
    fun aTileThatLostAStrokeIsReplaced() = runBlocking {
        val page = tiledPage()
        val stroke = data.db.tileDao().strokeFootprints(page.id).first()
        data.appRepository.strokeRepository.deleteAll(listOf(stroke.id))

        val plan = optimize(page.id)

        assertTrue(stroke.tileId in plan.deletions)
        assertTrue(data.db.tileDao().countedTilesOf(page.id).none { it.dirty })
    }

    @Test(timeout = 30000)
    fun aPageWhoseSheetChangedSizeIsTiledAgain() = runBlocking {
        val page = tiledPage()
        data.db.pageDao().update(page.copy(sheet = SheetSize(1000, 2000)))

        val plan = optimize(page.id)

        assertFalse(plan.isEmpty)
        assertTrue(optimize(page.id).isEmpty)
    }
}
