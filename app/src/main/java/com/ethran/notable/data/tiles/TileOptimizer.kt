package com.ethran.notable.data.tiles

import android.database.sqlite.SQLiteConstraintException
import androidx.room.withTransaction
import com.ethran.notable.data.db.AppDatabase
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.db.StrokeTile
import com.ethran.notable.data.db.toPlacedTile
import com.ethran.notable.data.db.toTile
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.io.TilePreviews
import com.ethran.notable.screenLongSide
import com.ethran.notable.screenShortSide
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

/** The most a tile's strokes may cost in memory before it is split. */
const val TILE_CAP_BYTES = 2L * 1024 * 1024

/** How a page with [sheet] is tiled: cells as large as the sheet, or as the screen on an infinite page. */
fun tileLimitsFor(sheet: SheetSize?): TileLimits = TileLimits(
    capBytes = TILE_CAP_BYTES,
    minSide = (screenShortSide / 8).coerceAtLeast(1),
    cellWidth = sheet?.width ?: screenShortSide,
    cellHeight = sheet?.height ?: screenLongSide,
)

/**
 * The optimization pass: fits the tiles of edited pages to their strokes. Saves only mark pages
 * ([markForFitting]); the pass runs when a document is closed and before a sync ([optimizeEdited]).
 *
 * Pages are read and planned in parallel, outside any transaction. Each page is then written in a
 * short transaction of its own, as plans go, unless it changed since it was read: then it is read
 * and planned again within the transaction. Each page fitted then gets the [TilePreviews] it misses.
 */
@Singleton
class TileOptimizer @Inject constructor(
    private val db: AppDatabase,
    private val previews: TilePreviews,
) {
    private val log = ShipBook.getLogger("TileOptimizer")
    private val passMutex = Mutex()
    private val edited = HashSet<String>()
    private var swept = false

    /** Marks [pageIds], edited or shown, to be fitted by the next [optimizeEdited]. */
    fun markForFitting(pageIds: Collection<String>) {
        if (pageIds.isEmpty()) return
        synchronized(edited) { edited += pageIds }
    }

    /** Fits the tiles of every page edited since the last pass. A page that fails stays marked. */
    suspend fun optimizeEdited() = passMutex.withLock {
        if (!swept) {
            swept = true
            withContext(Dispatchers.IO) { previews.deleteMissingPages(db.pageDao().getAllIds().toHashSet()) }
        }
        val pageIds = synchronized(edited) { edited.toList().also { edited.clear() } }
        if (pageIds.isEmpty()) return@withLock
        val start = System.currentTimeMillis()
        val results = optimize(pageIds)
        val failed = results.filterValues { it.isFailure }.keys
        val unchanged = results.values.count { it.getOrNull()?.isEmpty == true }
        markForFitting(failed)
        log.i("Tiled ${pageIds.size} page(s) in ${System.currentTimeMillis() - start} ms, $unchanged unchanged, ${failed.size} failed")
    }

    /** Fits the tiles of [pageIds]; each result is what changed, null for a page that is gone. */
    suspend fun optimize(pageIds: Collection<String>): Map<String, Result<TilePlan?>> = coroutineScope {
        val readers = Semaphore(PARALLEL_READS)
        pageIds.distinct().map { pageId ->
            async {
                pageId to try {
                    Result.success(optimizePage(pageId, readers).also { previews.refresh(pageId) })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.e("Tiling page $pageId failed", e)
                    Result.failure(e)
                }
            }
        }.awaitAll().toMap()
    }

    private suspend fun optimizePage(pageId: String, readers: Semaphore): TilePlan? {
        val planned = readers.withPermit {
            withContext(Dispatchers.IO) { fittedPage(pageId)?.let { Planned(it, UNCHANGED) } ?: readAndPlan(pageId) }
        } ?: return null
        if (planned.plan.isEmpty) return planned.plan
        return try {
            db.withTransaction {
                val page = db.pageDao().getById(pageId) ?: return@withTransaction null
                val plan = if (page.updatedAt == planned.page.updatedAt && page.sheet == planned.page.sheet) planned.plan
                else readAndPlan(pageId)?.plan ?: return@withTransaction null
                write(pageId, plan)
            }
        } catch (e: SQLiteConstraintException) {
            log.w("Strokes of page $pageId changed while it was tiled, tiling it again: ${e.message}")
            db.withTransaction { readAndPlan(pageId)?.let { write(pageId, it.plan) } }
        }
    }

    /**
     * The page [pageId] if it is as the last pass left it, so planning it again would change
     * nothing: every stroke is in a tile, no tile lost strokes, and each tile still fits its cell.
     */
    private suspend fun fittedPage(pageId: String): Page? {
        val dao = db.tileDao()
        if (dao.hasUntiledStrokes(pageId)) return null
        val page = db.pageDao().getById(pageId) ?: return null
        val limits = tileLimitsFor(page.sheet)
        val fitted = dao.countedTilesOf(pageId).all { counted ->
            val tile = counted.tile
            !counted.dirty && cellOf(tile.left.toFloat(), tile.top.toFloat(), limits)
                .contains(TileRect(tile.left, tile.top, tile.right, tile.bottom))
        }
        return page.takeIf { fitted }
    }

    private class Planned(val page: Page, val plan: TilePlan)

    private suspend fun readAndPlan(pageId: String): Planned? {
        val page = db.pageDao().getById(pageId) ?: return null
        val dao = db.tileDao()
        val footprints = dao.strokeFootprints(pageId)
        val stored = dao.tilesOf(pageId)
        val plan = withContext(Dispatchers.Default) {
            val assigned = HashMap<String, String>()
            footprints.forEach { footprint -> footprint.tileId?.let { assigned[footprint.id] = it } }
            planTiles(
                strokes = footprints.map { it.toTileStroke() },
                assigned = assigned,
                stored = stored.map { it.toPlacedTile() },
                limits = tileLimitsFor(page.sheet),
            )
        }
        return Planned(page, plan)
    }

    private suspend fun write(pageId: String, plan: TilePlan): TilePlan {
        if (plan.isEmpty) return plan
        val dao = db.tileDao()
        plan.deletions.chunked(SQL_BATCH).forEach { dao.deleteTiles(it) }
        dao.upsertTiles(plan.upserts.map { it.toTile(pageId) })
        dao.upsertAssignments(plan.assignments.map { (strokeId, tileId) -> StrokeTile(strokeId, tileId) })
        log.d(
            "Tiled page $pageId: ${plan.upserts.size} written, ${plan.deletions.size} deleted, " +
                "${plan.assignments.size} strokes moved"
        )
        return plan
    }

    private companion object {
        const val SQL_BATCH = 900
        const val PARALLEL_READS = 4
        val UNCHANGED = TilePlan(emptyList(), emptyList(), emptyMap())
    }
}
