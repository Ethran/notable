package com.ethran.notable.data.db

import androidx.lifecycle.LiveData
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Transaction
import androidx.room.Update
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.utils.logCallStack
import io.shipbook.shipbooksdk.Log
import kotlinx.coroutines.flow.Flow
import java.util.Date
import java.util.UUID
import javax.inject.Inject

@Entity(
    foreignKeys = [ForeignKey(
        entity = Folder::class,
        parentColumns = arrayOf("id"),
        childColumns = arrayOf("parentFolderId"),
        onDelete = ForeignKey.CASCADE
    ), ForeignKey(
        entity = Notebook::class,
        parentColumns = arrayOf("id"),
        childColumns = arrayOf("notebookId"),
        onDelete = ForeignKey.CASCADE
    )]
)
data class Page(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    /**
     * [positionX], [positionY]: the page point at the top-left corner of the view when the page was
     * last shown on this device, in page pixels. Device-local: sync never reads them.
     */
    @ColumnInfo(defaultValue = "0") val positionX: Int = 0,
    @ColumnInfo(defaultValue = "0") val positionY: Int = 0,
    @ColumnInfo(index = true) val notebookId: String? = null,
    @ColumnInfo(defaultValue = "blank") val background: String = "blank", // path or native subtype
    @ColumnInfo(defaultValue = "native") val backgroundType: String = "native", // image, imageRepeating, coverImage, native
    /** The page's sheet; null for an infinite canvas. */
    @Embedded(prefix = "sheet") val sheet: SheetSize? = null,
    @ColumnInfo(index = true) val parentFolderId: String? = null,
    val createdAt: Date = Date(), val updatedAt: Date = Date()
)

data class PageWithData(
    @Embedded val page: Page,
    @Relation(
        parentColumn = "id",
        entityColumn = "pageId",
        entity = Stroke::class
    ) val strokes: List<Stroke>,
    @Relation(
        parentColumn = "id",
        entityColumn = "pageId",
        entity = Image::class
    ) val images: List<Image>
)


// DAO
@Dao
interface PageDao {
    @Query("SELECT * FROM page WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<Page>

    @Query("SELECT * FROM page WHERE id = (:pageId)")
    suspend fun getById(pageId: String): Page?

    @Transaction
    @Query("SELECT * FROM page WHERE id =:pageId")
    suspend fun getPageWithDataById(pageId: String): PageWithData?

    @Query("UPDATE page SET positionX=:positionX, positionY=:positionY WHERE id =:pageId")
    suspend fun updatePosition(pageId: String, positionX: Int, positionY: Int)

    // Bump only the edit timestamp, without a read-modify-write of the whole row. updatedAt is
    // stored as epoch millis (Date <-> Long converter), so a Long here matches the column format.
    // It only moves forward: past a later time stamped meanwhile, such as one sync anchored an
    // upload to, so the page stays dirty for sync.
    @Query("UPDATE page SET updatedAt=MAX(:updatedAt, updatedAt + 1) WHERE id =:pageId")
    suspend fun touchUpdatedAt(pageId: String, updatedAt: Long)

    @Query("SELECT updatedAt FROM page WHERE id = :pageId")
    suspend fun getUpdatedAt(pageId: String): Long?

    @Query("SELECT * FROM page WHERE notebookId is null AND parentFolderId is :folderId")
    fun getSinglePagesInFolder(folderId: String? = null): LiveData<List<Page>>

    @Query("SELECT id FROM page WHERE notebookId = :notebookId")
    suspend fun getPageIdsForNotebook(notebookId: String): List<String>

    @Query("SELECT id FROM page WHERE notebookId = :notebookId")
    fun getIdsFlow(notebookId: String): Flow<List<String>>

    @Query("SELECT id FROM page")
    suspend fun getAllIds(): List<String>

    @IgnorableReturnValue
    @Insert
    suspend fun create(page: Page): Long

    @Update
    suspend fun update(page: Page)

    @Query("DELETE FROM page WHERE id = :pageId")
    suspend fun delete(pageId: String)
}

class PageRepository @Inject constructor(
    private val db: PageDao
) {
    /** Inserts [page]; returns its SQLite row id, which callers rarely need (pages key on [Page.id]). */
    @IgnorableReturnValue
    suspend fun create(page: Page): Long {
        return db.create(page)
    }

    suspend fun updatePosition(id: String, positionX: Int, positionY: Int) {
        return db.updatePosition(id, positionX, positionY)
    }

    /** Advance a page's edit timestamp — the per-page dirty signal for incremental sync. */
    suspend fun touchUpdatedAt(pageId: String, updatedAt: Long = System.currentTimeMillis()) {
        if (pageId.isEmpty()) return
        db.touchUpdatedAt(pageId, updatedAt)
    }

    /** [pageId]'s updatedAt in epoch millis; null if there is no such page. */
    suspend fun getUpdatedAt(pageId: String): Long? = db.getUpdatedAt(pageId)

    suspend fun getById(pageId: String): Page? {
        if (pageId.isEmpty())
        {
            Log.e("PageRepository", "PageId is empty!!")
            logCallStack("PageRepository.getById")
            return null
        }
        val page = db.getById(pageId)
        if (page == null) {
            Log.w("PageRepository", "Page not found: $pageId")
        }
        return page
    }

    suspend fun getByIds(ids: List<String>): List<Page> {
        return db.getByIds(ids)
    }

    suspend fun getPageIdsForNotebook(notebookId: String): List<String> {
        return db.getPageIdsForNotebook(notebookId)
    }

    /** The ids of the pages that the notebook has here. It may list more, which a sync still brings. */
    fun getIdsFlow(notebookId: String): Flow<List<String>> = db.getIdsFlow(notebookId)

    /** The ids of all pages. */
    suspend fun getAllIds(): List<String> = db.getAllIds()

    suspend fun getWithDataById(pageId: String): PageWithData? {
        val data = db.getPageWithDataById(pageId)
        if (data == null) {
            Log.w("PageRepository", "Page not found: $pageId")
            return null
        }
        // Normalize legacy raw-pressure rows on load; in-memory strokes are always [0,1].
        return data.copy(strokes = data.strokes.map { it.withNormalizedPressure() })
    }


    fun getSinglePagesInFolder(folderId: String? = null): LiveData<List<Page>> {
        return db.getSinglePagesInFolder(folderId)
    }

    suspend fun update(page: Page) {
        return db.update(page)
    }

    suspend fun delete(pageId: String) {
        return db.delete(pageId)
    }


}

fun Page.getBackgroundType(): BackgroundType {
    return BackgroundType.fromKey(backgroundType)
}
