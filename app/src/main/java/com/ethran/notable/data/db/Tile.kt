package com.ethran.notable.data.db

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import androidx.room.withTransaction
import com.ethran.notable.data.PageMemoryModel
import com.ethran.notable.data.tiles.InkBounds
import com.ethran.notable.data.tiles.PlacedTile
import com.ethran.notable.data.tiles.TileRect
import com.ethran.notable.data.tiles.TileStroke

/**
 * A region of a page whose strokes load together, in page pixels. Derived from the page's strokes
 * by [com.ethran.notable.data.tiles.TileOptimizer] and never synced: a page without tiles loads
 * whole.
 */
@Entity(
    foreignKeys = [ForeignKey(
        entity = Page::class,
        parentColumns = ["id"],
        childColumns = ["pageId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("pageId")]
)
data class Tile(
    @PrimaryKey val id: String,
    val pageId: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val inkLeft: Float?,
    val inkTop: Float?,
    val inkRight: Float?,
    val inkBottom: Float?,
    val strokeCount: Int,
    val costBytes: Long,
)

/** The tile a stroke belongs to. A stroke without a row isn't tiled yet. */
@Entity(
    foreignKeys = [
        ForeignKey(entity = Stroke::class, parentColumns = ["id"], childColumns = ["strokeId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = Tile::class, parentColumns = ["id"], childColumns = ["tileId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("tileId")]
)
data class StrokeTile(
    @PrimaryKey val strokeId: String,
    val tileId: String,
)

/** A stroke's bounding box, the size of its stored points and its tile, read without its points. */
data class StrokeFootprint(
    val id: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val blobBytes: Long,
    val tileId: String?,
) {
    fun toTileStroke() = TileStroke(id, left, top, right, bottom, PageMemoryModel.estimateResidentBytes(1, blobBytes))
}

@Dao
interface TileDao {
    @Query(
        "SELECT s.id AS id, s.`left` AS `left`, s.top AS top, s.`right` AS `right`, s.bottom AS bottom, " +
            "LENGTH(s.points) AS blobBytes, st.tileId AS tileId " +
            "FROM Stroke s LEFT JOIN StrokeTile st ON st.strokeId = s.id WHERE s.pageId = :pageId"
    )
    suspend fun strokeFootprints(pageId: String): List<StrokeFootprint>

    @Query("SELECT * FROM Tile WHERE pageId = :pageId")
    suspend fun tilesOf(pageId: String): List<Tile>

    @Query(
        "SELECT t.*, COUNT(st.strokeId) AS tiledCount FROM Tile t LEFT JOIN StrokeTile st ON st.tileId = t.id " +
            "WHERE t.pageId = :pageId GROUP BY t.id"
    )
    suspend fun countedTilesOf(pageId: String): List<CountedTile>

    @Query("SELECT * FROM Tile WHERE id = :tileId")
    suspend fun tile(tileId: String): Tile?

    @Query("SELECT COUNT(*) FROM StrokeTile WHERE tileId = :tileId")
    suspend fun tiledCount(tileId: String): Int

    @Query("SELECT DISTINCT tileId FROM StrokeTile WHERE strokeId IN (:strokeIds)")
    suspend fun tilesHolding(strokeIds: List<String>): List<String>

    @Upsert
    suspend fun upsertTiles(tiles: List<Tile>)

    @Query("DELETE FROM Tile WHERE id IN (:ids)")
    suspend fun deleteTiles(ids: List<String>)

    @Upsert
    suspend fun upsertAssignments(rows: List<StrokeTile>)

    @Query("SELECT EXISTS(SELECT 1 FROM Tile WHERE pageId = :pageId)")
    suspend fun hasTiles(pageId: String): Boolean

    @Query(
        "SELECT p.id FROM Page p WHERE EXISTS(SELECT 1 FROM Stroke s WHERE s.pageId = p.id) " +
            "AND NOT EXISTS(SELECT 1 FROM Tile t WHERE t.pageId = p.id)"
    )
    suspend fun untiledPages(): List<String>

    @Query(
        "SELECT EXISTS(SELECT 1 FROM Stroke s LEFT JOIN StrokeTile st ON st.strokeId = s.id " +
            "WHERE s.pageId = :pageId AND st.strokeId IS NULL)"
    )
    suspend fun hasUntiledStrokes(pageId: String): Boolean

    @Query(
        "SELECT s.*, st.tileId AS tileId FROM Stroke s LEFT JOIN StrokeTile st ON st.strokeId = s.id " +
            "WHERE s.pageId = :pageId AND (st.tileId IS NULL OR st.tileId IN (:tileIds))"
    )
    suspend fun untiledStrokesAnd(pageId: String, tileIds: List<String>): List<TiledStroke>

    @Query(
        "SELECT s.*, st.tileId AS tileId FROM Stroke s LEFT JOIN StrokeTile st ON st.strokeId = s.id " +
            "WHERE s.pageId = :pageId AND st.strokeId IS NULL"
    )
    suspend fun untiledStrokesOf(pageId: String): List<TiledStroke>

    @Query(
        "SELECT s.*, st.tileId AS tileId FROM Stroke s JOIN StrokeTile st ON st.strokeId = s.id " +
            "WHERE st.tileId IN (:tileIds)"
    )
    suspend fun strokesOf(tileIds: List<String>): List<TiledStroke>

    @Query(
        "SELECT COUNT(*) AS count, COALESCE(SUM(LENGTH(s.points)), 0) AS pointBytes FROM Stroke s LEFT JOIN StrokeTile st ON st.strokeId = s.id " +
            "WHERE s.pageId = :pageId AND st.strokeId IS NULL"
    )
    suspend fun untiledStrokeStats(pageId: String): StoredStrokeStats

    @Query("SELECT * FROM Image WHERE pageId = :pageId")
    suspend fun imagesOf(pageId: String): List<Image>

    @Query("SELECT * FROM Page WHERE id = :pageId")
    suspend fun pageOf(pageId: String): Page?
}

/**
 * A tile with the number of strokes still in it: fewer than its [Tile.strokeCount] once one was
 * saved again or deleted since it was tiled.
 */
data class CountedTile(
    @Embedded val tile: Tile,
    val tiledCount: Int,
) {
    /** Whether strokes left the tile since it was tiled, so it no longer matches its preview. */
    val dirty: Boolean get() = tiledCount != tile.strokeCount
}

/** A stroke with its tile; null if it isn't tiled yet. */
data class TiledStroke(
    @Embedded val stroke: Stroke,
    val tileId: String?,
)

/** Reads tiles and the strokes they hold. */
class TileRepository(private val db: AppDatabase) {
    suspend fun hasTiles(pageId: String): Boolean = db.tileDao().hasTiles(pageId)

    suspend fun tilesOf(pageId: String): List<PlacedTile> = db.tileDao().tilesOf(pageId).map { it.toPlacedTile() }

    /** What [pageId]'s strokes not tiled yet cost in memory once loaded. */
    suspend fun untiledCostBytes(pageId: String): Long {
        val stats = db.tileDao().untiledStrokeStats(pageId)
        return PageMemoryModel.estimateResidentBytes(stats.count, stats.pointBytes)
    }

    /** Runs [block] in one transaction, so the tiles it reads match the strokes it reads. */
    suspend fun <T> read(block: suspend TileDao.() -> T): T = db.withTransaction { db.tileDao().block() }
}

fun Tile.toPlacedTile() = PlacedTile(
    id = id,
    rect = TileRect(left, top, right, bottom),
    costBytes = costBytes,
    strokeCount = strokeCount,
    inkBounds = if (inkLeft != null && inkTop != null && inkRight != null && inkBottom != null)
        InkBounds(inkLeft, inkTop, inkRight, inkBottom) else null,
)

fun PlacedTile.toTile(pageId: String) = Tile(
    id = id,
    pageId = pageId,
    left = rect.left,
    top = rect.top,
    right = rect.right,
    bottom = rect.bottom,
    inkLeft = inkBounds?.left,
    inkTop = inkBounds?.top,
    inkRight = inkBounds?.right,
    inkBottom = inkBounds?.bottom,
    strokeCount = strokeCount,
    costBytes = costBytes,
)
