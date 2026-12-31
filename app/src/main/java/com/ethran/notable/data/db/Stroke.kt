package com.ethran.notable.data.db

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.room.*
import com.ethran.notable.editor.utils.Pen
import java.util.Date
import java.util.UUID
import javax.inject.Inject

/**
 * The value of [Stroke.maxPressure] marking that the stroke's point pressures are
 * normalized to [0, 1]. Every in-memory stroke must be in this state; stored rows may still
 * carry a raw digitizer scale (e.g. 4096) and are converted on load via [withNormalizedPressure].
 */
const val MAX_PRESSURE_NORMALIZED = 1

@kotlinx.serialization.Serializable
data class StrokePoint(
    val x: Float,                   // with scroll
    val y: Float,                   // with scroll
    val pressure: Float? = null,    // normalized to [0, 1] in memory; raw digitizer scale in stored rows
    val tiltX: Int? = null,         // tilt values in degrees, -90 to 90
    val tiltY: Int? = null,
    val dt: UShort? = null,         // delta time in milliseconds, from first point in stroke, not used yet.
)

/**
 * Returns this stroke with pressure normalized to [0, 1] and [Stroke.maxPressure] set to
 * [MAX_PRESSURE_NORMALIZED]. Already-normalized strokes are returned as-is, so this is a
 * cheap idempotent guard applied wherever strokes enter memory (DB load, sync import).
 */
fun Stroke.withNormalizedPressure(): Stroke {
    if (maxPressure == MAX_PRESSURE_NORMALIZED) return this
    val max = maxPressure.toFloat()
    if (max <= 0f) return copy(maxPressure = MAX_PRESSURE_NORMALIZED)
    return copy(points = points.withNormalizedPressure(max), maxPressure = MAX_PRESSURE_NORMALIZED)
}

@Entity(
    foreignKeys = [ForeignKey(
        entity = Page::class,
        parentColumns = arrayOf("id"),
        childColumns = arrayOf("pageId"),
        onDelete = ForeignKey.CASCADE
    )]
)
data class Stroke(
    @PrimaryKey
    val id: String = UUID.randomUUID().toString(),
    val size: Float,
    val pen: Pen,
    @ColumnInfo(defaultValue = "0xFF000000")
    val color: Int = 0xFF000000.toInt(),
    // Denominator of the stored pressure values: MAX_PRESSURE_NORMALIZED (1) for normalized
    // [0,1] pressure, or the capture device's raw max (e.g. 4096). See withNormalizedPressure().
    @ColumnInfo(defaultValue = "4096")
    val maxPressure: Int = 4096, // In SB2 is set to 1. In SB1 it was set to max pressure of the device.

    val top: Float,
    val bottom: Float,
    val left: Float,
    val right: Float,

    val points: StrokePoints,

    @ColumnInfo(index = true)
    val pageId: String,

    val createdAt: Date = Date(),
    val updatedAt: Date = Date()
)

/** How many strokes a page has and how many bytes their points take in the database. */
data class StoredStrokeStats(val count: Int, val pointBytes: Long)

// DAO
@Dao
interface StrokeDao {
    @Insert
    suspend fun create(stroke: Stroke): Long

    @Insert
    suspend fun create(strokes: List<Stroke>)

    @Update
    suspend fun update(stroke: Stroke)

    @Update
    suspend fun update(strokes: List<Stroke>)

    @Upsert
    suspend fun upsert(strokes: List<Stroke>)

    @Query("DELETE FROM stroke WHERE id IN (:ids)")
    suspend fun deleteAll(ids: List<String>)

    // Used to estimate a page's resident memory cost *before* loading it (cache admission control).
    // LENGTH() on a BLOB returns its byte count; COALESCE keeps an empty page at 0 instead of null.
    @Query("SELECT COUNT(*) AS count, COALESCE(SUM(LENGTH(points)), 0) AS pointBytes FROM stroke WHERE pageId = :pageId")
    suspend fun measurePageStrokes(pageId: String): StoredStrokeStats

    // A pencil held flat shades as far as this beside the stroke's bounds (largestShade).
    @Query(
        "SELECT * FROM stroke WHERE pageId = :pageId " +
            "AND bottom + 5 * size + 22 > :top AND top - 5 * size - 22 < :bottom"
    )
    suspend fun getBetween(pageId: String, top: Int, bottom: Int): List<Stroke>

    @Transaction
    @Query("SELECT * FROM stroke WHERE id =:strokeId")
    suspend fun getById(strokeId: String): Stroke

}

class StrokeRepository @Inject constructor(
    private val db: StrokeDao
) {

    suspend fun create(stroke: Stroke): Long {
        return db.create(stroke)
    }

    suspend fun create(strokes: List<Stroke>) {
        return db.create(strokes)
    }

    suspend fun update(stroke: Stroke) {
        return db.update(stroke)
    }

    suspend fun update(strokes: List<Stroke>) {
        return db.update(strokes)
    }

    /** Inserts [strokes], replacing the stored ones with the same ids. */
    suspend fun upsert(strokes: List<Stroke>) {
        return db.upsert(strokes)
    }

    suspend fun deleteAll(ids: List<String>) {
        ids.chunked(900).forEach { batch ->
            db.deleteAll(batch)
        }
    }

    /** What a page's strokes take in the database; for pre-load cache cost estimation. */
    suspend fun measurePageStrokes(pageId: String): StoredStrokeStats = db.measurePageStrokes(pageId)

    /** The strokes of a page that show between [top] and [bottom] of it, which may lie off its sheet. */
    suspend fun getBetween(pageId: String, top: Int, bottom: Int): List<Stroke> =
        db.getBetween(pageId, top, bottom).map { it.withNormalizedPressure() }

    suspend fun getStrokeWithPointsById(strokeId: String): Stroke {
        return db.getById(strokeId).withNormalizedPressure()
    }
}
