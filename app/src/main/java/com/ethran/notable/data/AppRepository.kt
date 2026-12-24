package com.ethran.notable.data

import com.ethran.notable.data.datastore.GlobalAppSettings
import androidx.room.withTransaction
import com.ethran.notable.data.db.AppDatabase
import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.FolderRepository
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.ImageRepository
import com.ethran.notable.data.db.KvProxy
import com.ethran.notable.data.db.NotebookSyncStateRepository
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.db.PageRepository
import com.ethran.notable.data.db.PageSyncState
import com.ethran.notable.data.db.PageSyncStateRepository
import com.ethran.notable.data.db.PageWithData
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokeRepository
import com.ethran.notable.data.db.TileRepository
import com.ethran.notable.data.db.getPageIndex
import com.ethran.notable.data.db.newPage
import com.ethran.notable.data.events.AppEvent
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.tiles.TileOptimizer
import com.ethran.notable.sync.downloadedPageRow
import io.shipbook.shipbooksdk.ShipBook
import java.util.Date
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private val log = ShipBook.getLogger("appRepository")

@Singleton
class AppRepository @Inject constructor(
    val bookRepository: BookRepository,
    val pageRepository: PageRepository,
    val strokeRepository: StrokeRepository,
    val imageRepository: ImageRepository,
    val folderRepository: FolderRepository,
    val notebookSyncStateRepository: NotebookSyncStateRepository,
    val pageSyncStateRepository: PageSyncStateRepository,
    val kvProxy: KvProxy,
    private val db: AppDatabase,
    private val tileOptimizer: TileOptimizer,
) {
    val tileRepository = TileRepository(db)

    fun recordLastOpenedPage(pageId: String) {
        kvProxy.updateAppSettings { it.withLastOpenedPage(pageId) }
    }

    /** Deletes the page and its notebook entry together, then cleans up Quick Nav. */
    suspend fun deletePage(pageId: String) {
        db.withTransaction {
            val page = pageRepository.getById(pageId) ?: return@withTransaction
            page.notebookId?.let { bookRepository.removePage(it, pageId) }
            pageRepository.delete(pageId)
        }
        kvProxy.updateAppSettings { settings ->
            settings.copy(quickNavPages = settings.quickNavPages.filterNot { it == pageId })
        }
    }

    /** A notebook page belongs to its notebook's folder. */
    suspend fun getPageFolderId(pageId: String): String? {
        val page = pageRepository.getById(pageId) ?: return null
        val notebookId = page.notebookId ?: return page.parentFolderId
        return bookRepository.getById(notebookId)?.parentFolderId
    }

    /**
     * The atomic sync commit point, at page granularity. In one Room
     * transaction: mark the notebook synced, upsert the freshly transferred pages' [PageSyncState]
     * rows, and delete rows for pages that left the notebook. Pages skipped this sync keep their
     * existing rows untouched. A crash before this commits leaves *no* per-page rows for the
     * transfer, so the next sync re-transfers exactly those pages.
     *
     * Network-only follow-ups (remote GC, tombstone cleanup) stay OUTSIDE this transaction — the
     * caller runs them after it returns.
     */
    suspend fun commitNotebookSync(
        notebookId: String,
        localUpdatedAt: Date,
        remoteUpdatedAt: Date?,
        manifestEtag: String?,
        committedPageRows: List<PageSyncState>,
        departedPageIds: List<String>,
    ) {
        db.withTransaction {
            notebookSyncStateRepository.markSynced(
                notebookId = notebookId,
                localUpdatedAt = localUpdatedAt,
                remoteUpdatedAt = remoteUpdatedAt,
                remoteEtag = manifestEtag,
            )
            pageSyncStateRepository.upsertAll(committedPageRows)
            pageSyncStateRepository.deleteByIds(departedPageIds)
        }
    }
    /**
     * Replace a downloaded page's content in a single transaction: an interrupted download can no
     * longer leave a page with its old strokes deleted but new ones not yet inserted (sync P5).
     * A null [pageRepository.getWithDataById] result means the page row is absent -> create it.
     * The row keeps this device's view position and sheet ([downloadedPageRow]).
     */
    suspend fun replaceDownloadedPage(page: Page, strokes: List<Stroke>, images: List<Image>) {
        db.withTransaction {
            val existing = pageRepository.getWithDataById(page.id)
            val row = downloadedPageRow(page, existing?.page)
            if (existing != null) {
                strokeRepository.deleteAll(existing.strokes.map { it.id })
                imageRepository.deleteAll(existing.images.map { it.id })
                pageRepository.update(row)
            } else {
                pageRepository.create(row)
            }
            strokeRepository.create(strokes)
            imageRepository.create(images)
        }
        if (strokes.isNotEmpty()) tileOptimizer.markForFitting(listOf(page.id))
    }

    /**
     * The page after [pageId] in the notebook, made at the end if [pageId] is the last one. Null if
     * the notebook is gone, as when sync deleted it while it was open.
     */
    suspend fun getNextPageIdFromBookAndPageOrCreate(
        notebookId: String,
        pageId: String
    ): String? {
        val index = getNextPageIdFromBookAndPage(notebookId, pageId)
        if (index != null)
            return index
        val book = bookRepository.getById(notebookId = notebookId) ?: return null
        // creating a new page
        val page = book.newPage()
        pageRepository.create(page)
        bookRepository.addPage(notebookId, page.id)
        return page.id
    }

    suspend fun getNextPageIdFromBookAndPage(
        notebookId: String,
        pageId: String
    ): String? {
        val book = bookRepository.getById(notebookId = notebookId) ?: return null
        val index = book.getPageIndex(pageId)
        if (index == -1 || index == book.pageIds.size - 1)
            return null
        return book.pageIds[index + 1]
    }

    suspend fun getPreviousPageIdFromBookAndPage(
        notebookId: String,
        pageId: String
    ): String? {
        val book = bookRepository.getById(notebookId = notebookId) ?: return null
        val index = book.getPageIndex(pageId)
        if (index <= 0) { // handles -1 and 0
            return null
        }
        return book.pageIds[index - 1]
    }

    suspend fun duplicatePage(pageId: String) {
        val pageWithData = pageRepository.getWithDataById(pageId)
        if (pageWithData == null) {
            log.w("duplicatePage: Missing page Data.")
            return
        }
        val notebookId = pageWithData.page.notebookId
        val duplicatedPageId = copyPage(pageWithData, notebookId)
        if (notebookId != null) {
            bookRepository.addPage(notebookId, duplicatedPageId, afterPageId = pageId)
        }
        if (pageWithData.strokes.isNotEmpty()) tileOptimizer.fitInBackground(listOf(duplicatedPageId))
    }

    /** Copies a notebook and its contents, excluding its external link. */
    suspend fun duplicateNotebook(notebookId: String): String? {
        val copiedWithStrokes = ArrayList<String>()
        val copyId = db.withTransaction {
            val source = bookRepository.getById(notebookId) ?: return@withTransaction null
            val pageIds = source.pageIds.map { UUID.randomUUID().toString() }
            val copy = source.copy(
                id = UUID.randomUUID().toString(),
                title = "${source.title} (copy)",
                pageIds = pageIds,
                openPageId = pageIds.firstOrNull(),
                linkedExternalUri = null,
                createdAt = Date(),
                updatedAt = Date()
            )
            bookRepository.createEmpty(copy)
            for ((sourcePageId, pageId) in source.pageIds.zip(pageIds)) {
                // Throwing rolls the whole copy back.
                val page = pageRepository.getWithDataById(sourcePageId)
                    ?: error("Page $sourcePageId of notebook $notebookId is missing")
                val _ = copyPage(page, copy.id, pageId)
                if (page.strokes.isNotEmpty()) copiedWithStrokes += pageId
            }
            copy.id
        }
        if (copyId != null && copiedWithStrokes.isNotEmpty()) {
            tileOptimizer.fitInBackground(copiedWithStrokes)
        }
        return copyId
    }

    /** Copies [source] with its strokes and images into [notebookId] as page [id]; returns [id]. */
    private suspend fun copyPage(
        source: PageWithData, notebookId: String?, id: String = UUID.randomUUID().toString()
    ): String {
        val now = Date()
        pageRepository.create(
            source.page.copy(
                id = id, notebookId = notebookId, positionY = 0, positionX = 0,
                createdAt = now, updatedAt = now,
            )
        )
        strokeRepository.create(source.strokes.map {
            it.copy(id = UUID.randomUUID().toString(), pageId = id, createdAt = now, updatedAt = now)
        })
        imageRepository.create(source.images.map {
            it.copy(id = UUID.randomUUID().toString(), pageId = id, createdAt = now, updatedAt = now)
        })
        return id
    }

    /** Whether [notebookId]'s pages follow its PDF. The page loader checks separately whether to watch the file. */
    @Deprecated(OBSERVING_FILES_DEPRECATED)
    suspend fun isObservable(notebookId: String?): Boolean {
        if (notebookId == null) return false
        val book = bookRepository.getById(notebookId = notebookId) ?: return false
        return BackgroundType.fromKey(book.defaultBackgroundType) == BackgroundType.AutoPdf
    }

    /**
     * Retrieves the 0-based index of a page within a notebook.
     *
     * @param notebookId The ID of the notebook containing the page (must not be null).
     * @param pageId The ID of the page to find.
     * @return The 0-based index of the page within the notebook's page list. Returns -1 if the page is not found.
     * @throws NoSuchElementException if the notebook with the given notebookId is not found.
     */
    suspend fun getPageNumber(notebookId: String, pageId: String): Int {
        // Fetch the book or throw an exception if it doesn't exist.
        val book = bookRepository.getById(notebookId)
            ?: throw NoSuchElementException("Notebook with ID '$notebookId' not found.")

        return book.getPageIndex(pageId)
    }

    suspend fun createNewQuickPage(parentFolderId: String? = null): String? {
        val page = Page(
            notebookId = null,
            background = GlobalAppSettings.current.defaultNativeTemplate,
            backgroundType = BackgroundType.Native.key,
            parentFolderId = parentFolderId
        )
        try {
            pageRepository.create(page)
        } catch (e: android.database.sqlite.SQLiteConstraintException) {
            log.e("Failed to create page: ${e.message}")
            // it should return something like a result
            return null
        }
        return page.id
    }

    /**
     * Creates a page right after [afterPageId], or at the end when it is null or gone. Returns its
     * id, or null if it failed, which is logged here.
     */
    @IgnorableReturnValue
    suspend fun newPageInBook(notebookId: String, afterPageId: String?): String? {
        try {
            val book = bookRepository.getById(notebookId) ?: run {
                log.e("newPageInBook: notebook $notebookId not found")
                return null
            }
            val page = book.newPage()
            pageRepository.create(page)
            bookRepository.addPage(notebookId, page.id, afterPageId)
            return page.id
        } catch (e: Exception) {
            log.e("Failed to create page in book: ${e.message}")
            return null
        }
    }

}
