package com.ethran.notable.data

import android.content.Context
import com.ethran.notable.editor.utils.canSavePreview
import com.ethran.notable.editor.utils.deletePagePreviews
import com.ethran.notable.editor.utils.saveScreenPreview
import com.ethran.notable.io.deleteFoldersOfMissingPages
import com.ethran.notable.io.deleteLegacyScreenPreviews
import com.ethran.notable.io.pagePreviewFolders
import com.ethran.notable.io.pictureKeyOf
import com.ethran.notable.utils.onError
import dagger.hilt.android.qualifiers.ApplicationContext
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds

/**
 * Writes the screen preview of each page the editor leaves, from the screen bitmap it left on
 * [PageDataManager]'s shelf, for the editor's first paint when the page is opened again. Only a view
 * unzoomed and at the page's left edge is written; its vertical scroll is the one the page opens at.
 * Thumbnails are not made here: [com.ethran.notable.io.ThumbnailGenerator] renders them from the
 * database, whatever the view.
 *
 * It waits [SAVE_DELAY_MS] after the first page left since its last writes, saves every edit, then
 * writes every page left meanwhile, one at a time, each once however often it was left. A preview
 * is named after the page's key once saved ([com.ethran.notable.io.PictureKey]), which its bitmap
 * shows: no edit is made to a page while it is not shown. If saving fails, no preview is written,
 * as its revision would be wrong. So a page the user goes
 * straight back to is usually shown from its bitmap rather than wait for the write; the view has
 * taken the bitmap off the shelf by then, and nothing is written. While a page is written its
 * bitmap is off the shelf, so no view draws into it. The files of a page deleted meanwhile are
 * removed again.
 *
 * A singleton, so the previews of the pages left last are written after the editor closes too.
 */
@Singleton
class PagePreviewStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val pageDataManager: PageDataManager,
    private val appRepository: AppRepository,
    private val pageSaver: PageSaver,
) {
    private val log = ShipBook.getLogger("PagePreviewStore")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Pages left since the last writes, in the order they were left. Guarded by itself.
    private val requests = LinkedHashSet<String>()
    private val requested = Channel<Unit>(Channel.CONFLATED)
    private val _pagesLeft = Channel<List<String>>(Channel.UNLIMITED)

    /**
     * The pages left, in batches, once the editor has settled on another page ([SAVE_DELAY_MS])
     * and their edits are saved, for one consumer, the thumbnail queue: a page's thumbnail is
     * rendered once it is left, not at every save while it is edited. Kept until taken, so none is
     * lost however late it starts.
     */
    val pagesLeft: ReceiveChannel<List<String>> = _pagesLeft

    init {
        scope.launch {
            deleteLegacyScreenPreviews(context.filesDir)
            deleteFilesOfMissingPages()
            writeRequestedPreviews()
        }
    }

    /** Asks for the preview of [pageId], whose bitmap the view has just put on the shelf. */
    fun request(pageId: String) {
        synchronized(requests) { requests += pageId }
        requested.trySend(Unit)
    }

    private suspend fun writeRequestedPreviews() {
        while (true) {
            requested.receive()
            delay(SAVE_DELAY_MS.milliseconds)
            val pageIds = synchronized(requests) { requests.toList().also { requests.clear() } }
            val saved = saveAll()
            for (pageId in pageIds) write(pageId, saved)
            _pagesLeft.trySend(pageIds)
        }
    }

    // Deleting pages along with their notebook, folder or by a sync leaves their files; they go here,
    // once per process.
    private suspend fun deleteFilesOfMissingPages() {
        try {
            val folders = pagePreviewFolders(context.filesDir)
            deleteFoldersOfMissingPages(folders, appRepository.pageRepository.getAllIds().toHashSet())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w("Deleting the previews of deleted pages failed: ${e.message}")
        }
    }

    // Whether every edit made so far is in the database. A failed save is returned; only an
    // unexpected one is thrown.
    private suspend fun saveAll(): Boolean = try {
        var saved = true
        pageSaver.saveAll().onError {
            saved = false
            log.w("Saving the pages left failed, no previews written: ${it.userMessage}")
        }
        saved
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.w("Saving the pages left failed, no previews written: ${e.message}")
        false
    }

    private suspend fun write(pageId: String, saved: Boolean) {
        val borrowed = (if (saved) pageDataManager.takeBitmapToSave(pageId) else null) ?: return removeIfGone(pageId)
        val (bitmap, viewport) = borrowed
        try {
            // The page as saved: the bitmap, off the shelf, is drawn into no more.
            val page = appRepository.pageRepository.getById(pageId)
            if (page != null && canSavePreview(viewport, page.sheet, bitmap.width, bitmap.height)) {
                saveScreenPreview(context.filesDir, bitmap, pageId, viewport, pictureKeyOf(page, appRepository.bookRepository))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e("Writing the preview of page $pageId failed: ${e.message}", e)
        } finally {
            pageDataManager.putBack(pageId, borrowed)
        }
        removeIfGone(pageId)
    }

    // Deleting a page removes its files after removing its record, so whichever runs second
    // removes them.
    private suspend fun removeIfGone(pageId: String) {
        try {
            if (appRepository.pageRepository.getById(pageId) == null) deletePagePreviews(context.filesDir, pageId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w("Checking whether page $pageId still exists failed: ${e.message}")
        }
    }

    private companion object {
        const val SAVE_DELAY_MS = 2_000L
    }
}
