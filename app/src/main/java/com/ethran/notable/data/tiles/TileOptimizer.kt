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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 * short transaction of its own, one at a time as plans come, unless it changed since it was read:
 * then it is read and planned again within the transaction. Each page fitted then gets the
 * [TilePreviews] it misses. Pages never tiled are tiled at once by [tileUntiledPages].
 */
@Singleton
class TileOptimizer @Inject constructor(
    private val db: AppDatabase,
    private val previews: TilePreviews,
) {
    private val log = ShipBook.getLogger("TileOptimizer")
    private val passMutex = Mutex()
    private val edited = HashSet<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var backgroundJob: Job? = null
    private var backgroundPending = false
    private var swept = false

    /** Marks [pageIds], edited or shown, to be fitted by the next [optimizeEdited]. */
    fun markForFitting(pageIds: Collection<String>) {
        if (pageIds.isEmpty()) return
        synchronized(edited) { edited += pageIds }
    }

    /**
     * Marks [pageIds] (if any) and starts a background pass to fit all marked pages without
     * blocking the caller or bulk-generating previews. Concurrent calls coalesce into one pass.
     */
    fun fitInBackground(pageIds: Collection<String> = emptyList()) {
        synchronized(edited) {
            edited += pageIds
            if (edited.isEmpty()) return
            backgroundPending = true
            if (backgroundJob?.isActive == true) return
            backgroundJob = scope.launch {
                while (true) {
                    synchronized(edited) {
                        if (!backgroundPending) {
                            backgroundJob = null
                            return@launch
                        }
                        backgroundPending = false
                    }
                    optimizeEdited(refreshPreviews = false)
                }
            }
        }
    }

    internal fun cancelBackground() {
        synchronized(edited) {
            backgroundPending = false
            backgroundJob?.cancel()
            backgroundJob = null
        }
    }

    /** Fits the tiles of every page edited since the last pass. A page that fails stays marked. */
    suspend fun optimizeEdited(refreshPreviews: Boolean = true) = passMutex.withLock {
        if (!swept) {
            swept = true
            withContext(Dispatchers.IO) { previews.deleteMissingPages(db.pageDao().getAllIds().toHashSet()) }
        }
        val pageIds = synchronized(edited) { edited.toList().also { edited.clear() } }
        if (pageIds.isEmpty()) return@withLock
        val start = System.currentTimeMillis()
        val results = optimize(pageIds, refreshPreviews = refreshPreviews)
        val failed = results.filterValues { it.isFailure }.keys
        val unchanged = results.values.count { it.getOrNull()?.isEmpty == true }
        markForFitting(failed)
        log.i("Tiled ${pageIds.size} page(s) in ${System.currentTimeMillis() - start} ms, $unchanged unchanged, ${failed.size} failed")
    }

    /**
     * Tiles every page that has strokes and no tiles yet, such as all of them after the migration
     * that added tiles. Reports pages done and in total to [onProgress]. Returns how many it tiled.
     * Previews are left to render on demand so opening the app afterwards doesn't churn in the
     * background.
     */
    suspend fun tileUntiledPages(onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): Int = passMutex.withLock {
        val pageIds = withContext(Dispatchers.IO) { db.tileDao().untiledPages() }
        if (pageIds.isEmpty()) return@withLock 0
        val start = System.currentTimeMillis()
        onProgress(0, pageIds.size)
        val results = optimize(pageIds, onProgress, refreshPreviews = false)
        val failed = results.filterValues { it.isFailure }.keys
        log.i("Tiled ${pageIds.size} untiled page(s) in ${System.currentTimeMillis() - start} ms, ${failed.size} failed")
        pageIds.size - failed.size
    }

    /**
     * Fits the tiles of [pageIds]; each result is what changed, null for a page that is gone.
     *
     * Reading and planning are the heavy part, so a planner per processor does them, outside any
     * transaction. A single writer commits each plan as it comes, one page per transaction, and
     * reports pages done and in total to [onProgress].
     */
    suspend fun optimize(
        pageIds: Collection<String>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        refreshPreviews: Boolean = true,
    ): Map<String, Result<TilePlan?>> = coroutineScope {
        val ids = pageIds.distinct()
        val queue = Channel<String>(Channel.UNLIMITED)
        ids.forEach { queue.trySend(it) }
        queue.close()
        val planners = PLANNERS.coerceAtMost(ids.size)
        val planned = Channel<Pair<String, Result<Planned?>>>(capacity = planners)
        val running = List(planners) {
            launch(Dispatchers.IO) {
                for (pageId in queue) planned.send(pageId to catching(pageId) { plan(pageId) })
            }
        }
        launch {
            running.joinAll()
            planned.close()
        }
        val results = LinkedHashMap<String, Result<TilePlan?>>()
        for ((pageId, read) in planned) {
            results[pageId] = read.fold(
                onSuccess = { catching(pageId) { it?.let { page -> commit(pageId, page) } } },
                onFailure = { Result.failure(it) },
            )
            if (refreshPreviews && results.getValue(pageId).isSuccess) previews.refresh(pageId)
            onProgress(results.size, ids.size)
        }
        results
    }

    private suspend fun plan(pageId: String): Planned? =
        fittedPage(pageId)?.let { Planned(it, UNCHANGED) } ?: readAndPlan(pageId)

    private suspend fun <T> catching(pageId: String, block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.e("Tiling page $pageId failed", e)
        Result.failure(e)
    }

    // Writes [planned], or a plan made again within the transaction if the page changed since it was read.
    private suspend fun commit(pageId: String, planned: Planned): TilePlan? {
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
     * nothing: every stroke is in a tile, no tile lost strokes, and each occupied cell is still
     * covered exactly by its tiles.
     */
    private suspend fun fittedPage(pageId: String): Page? {
        val dao = db.tileDao()
        if (dao.hasUntiledStrokes(pageId)) return null
        val page = db.pageDao().getById(pageId) ?: return null
        val limits = tileLimitsFor(page.sheet)
        val cellAreas = HashMap<TileRect, Long>()
        for (counted in dao.countedTilesOf(pageId)) {
            if (counted.dirty) return null
            val tile = counted.tile
            val rect = TileRect(tile.left, tile.top, tile.right, tile.bottom)
            val cell = cellOf(tile.left.toFloat(), tile.top.toFloat(), limits)
            if (!cell.contains(rect)) return null
            cellAreas[cell] = (cellAreas[cell] ?: 0L) + rect.width.toLong() * rect.height
        }
        val fullCellArea = limits.cellWidth.toLong() * limits.cellHeight
        return page.takeIf { cellAreas.values.all { it == fullCellArea } }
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
        val PLANNERS = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val UNCHANGED = TilePlan(emptyList(), emptyList(), emptyMap())
    }
}
