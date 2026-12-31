package com.ethran.notable.data.db

import android.net.Uri
import androidx.core.net.toUri
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import java.util.Date
import java.util.UUID
import javax.inject.Inject


// Entity class for images
@Entity(
    foreignKeys = [ForeignKey(
        entity = Page::class,
        parentColumns = arrayOf("id"),
        childColumns = arrayOf("pageId"),
        onDelete = ForeignKey.CASCADE
    )]
)
data class Image(
    @PrimaryKey
    val id: String = UUID.randomUUID().toString(),

    var x: Int = 0,
    var y: Int = 0,
    val height: Int,
    val width: Int,

    // use uri instead of bytearray
    //val bitmap: ByteArray,
    val uri: String? = null,

    @ColumnInfo(index = true)
    val pageId: String,

    val createdAt: Date = Date(),
    val updatedAt: Date = Date()
)

/**
 * The address to open an image's file at. [uri] is one already, except for an image that an older
 * version downloaded: its row has a path, with the name percent-encoded as in an address.
 */
fun imageAddress(uri: String): Uri = (if (uri.startsWith("/")) "file://$uri" else uri).toUri()

// DAO for image operations
@Dao
interface ImageDao {
    @Insert
    suspend fun create(image: Image): Long

    @Insert
    suspend fun create(images: List<Image>)

    @Update
    suspend fun update(image: Image)

    @Update
    suspend fun update(images: List<Image>)

    @Upsert
    suspend fun upsert(images: List<Image>)

    @Query("DELETE FROM Image WHERE id IN (:ids)")
    suspend fun deleteAll(ids: List<String>)

    @Query("SELECT * FROM Image WHERE pageId = :pageId AND y + height > :top AND y < :bottom")
    suspend fun getBetween(pageId: String, top: Int, bottom: Int): List<Image>

    @Transaction
    @Query("SELECT * FROM Image WHERE id = :imageId")
    suspend fun getById(imageId: String): Image

    /** URIs only, for a page — used by sync GC to enumerate referenced media without loading
     *  the page's strokes (see NotebookSyncService.garbageCollectRemote). */
    @Query("SELECT uri FROM Image WHERE pageId = :pageId AND uri IS NOT NULL")
    suspend fun getUrisForPage(pageId: String): List<String>
}

// Repository for image operations
class ImageRepository @Inject constructor(
    private val db: ImageDao
) {

    suspend fun create(image: Image): Long {
        return db.create(image)
    }

    suspend fun create(
        imageUri: String,
        //position on canvas
        x: Int,
        y: Int,
        pageId: String,
        //size on canvas
        width: Int,
        height: Int
    ): Long {
        // Prepare the Image object with specified placement
        val imageToSave = Image(
            x = x,
            y = y,
            width = width,
            height = height,
            uri = imageUri,
            pageId = pageId
        )

        // Save the image to the database
        return db.create(imageToSave)
    }

    suspend fun create(images: List<Image>) {
        db.create(images)
    }

    /** The images of a page that show between [top] and [bottom] of it, which may lie off its sheet. */
    suspend fun getBetween(pageId: String, top: Int, bottom: Int): List<Image> = db.getBetween(pageId, top, bottom)

    suspend fun update(image: Image) {
        db.update(image)
    }

    suspend fun update(images: List<Image>) {
        db.update(images)
    }

    /** Inserts [images], replacing the stored ones with the same ids. */
    suspend fun upsert(images: List<Image>) {
        db.upsert(images)
    }

    suspend fun deleteAll(ids: List<String>) {
        ids.chunked(900).forEach { batch ->
            db.deleteAll(batch)
        }
    }

    suspend fun getUrisForPage(pageId: String): List<String> {
        return db.getUrisForPage(pageId)
    }

    suspend fun getImageWithPointsById(imageId: String): Image {
        return db.getById(imageId)
    }
}