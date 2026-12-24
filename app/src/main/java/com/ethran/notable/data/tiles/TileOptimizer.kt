package com.ethran.notable.data.tiles

import androidx.room.withTransaction
import com.ethran.notable.data.db.AppDatabase
import com.ethran.notable.data.db.StrokeTile
import com.ethran.notable.data.db.toPlacedTile
import com.ethran.notable.data.db.toTile
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.screenLongSide
import com.ethran.notable.screenShortSide
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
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
 * Keeps the tiles of saved pages fitted to their strokes: the optimization pass. Pages are queued
 * with [pagesSaved] and done one at a time, each in one transaction, so a save meanwhile can't add
 * or remove strokes between reading and writing them.
 */
@Singleton
class TileOptimizer @Inject constructor(private val db: AppDatabase) {
    private val log = ShipBook.getLogger("TileOptimizer")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = Channel<String>(Channel.UNLIMITED)
    private val queued = HashSet<String>()

    init {
        scope.launch {
            for (pageId in pending) {
                synchronized(queued) { queued -= pageId }
                try {
                    optimize(pageId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.e("Tiling page $pageId failed", e)
                }
            }
        }
    }

    /** Queues [pageIds], whose strokes were just saved, for the optimization pass. */
    fun pagesSaved(pageIds: Collection<String>) {
        for (pageId in pageIds) {
            if (synchronized(queued) { queued.add(pageId) }) pending.trySend(pageId)
        }
    }

    /** Fits [pageId]'s tiles to its strokes and returns what changed; null if the page is gone. */
    suspend fun optimize(pageId: String): TilePlan? = db.withTransaction {
        val page = db.pageDao().getById(pageId) ?: return@withTransaction null
        val dao = db.tileDao()
        val footprints = dao.strokeFootprints(pageId)
        val assigned = HashMap<String, String>()
        footprints.forEach { footprint -> footprint.tileId?.let { assigned[footprint.id] = it } }
        val plan = planTiles(
            strokes = footprints.map { it.toTileStroke() },
            assigned = assigned,
            stored = dao.tilesOf(pageId).map { it.toPlacedTile() },
            limits = tileLimitsFor(page.sheet),
        )
        if (!plan.isEmpty) {
            plan.deletions.chunked(SQL_BATCH).forEach { dao.deleteTiles(it) }
            dao.upsertTiles(plan.upserts.map { it.toTile(pageId) })
            dao.upsertAssignments(plan.assignments.map { (strokeId, tileId) -> StrokeTile(strokeId, tileId) })
            log.d(
                "Tiled page $pageId: ${plan.upserts.size} written, ${plan.deletions.size} deleted, " +
                    "${plan.assignments.size} strokes moved"
            )
        }
        plan
    }

    private companion object {
        const val SQL_BATCH = 900
    }
}
