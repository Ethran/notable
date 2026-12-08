package com.ethran.notable.data

import android.content.Context
import com.ethran.notable.editor.utils.canSavePreview
import com.ethran.notable.editor.utils.deletePagePreviews
import com.ethran.notable.editor.utils.saveHQPagePreview
import com.ethran.notable.io.deleteFoldersOfMissingPages
import com.ethran.notable.io.deleteLegacyPreviews
import com.ethran.notable.io.thumbnailFolders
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
 * Writes the preview of each page the editor leaves, from the screen bitmap it left on
 * [PageDataManager]'s shelf. Only a view unzoomed and at the page's left edge is written; its
 * vertical scroll is the one the page opens at. Then, once their edits are saved, it hands the
 * pages to the thumbnail queue ([pagesLeft]).
 *
 * It waits [SAVE_DELAY_MS] after the first page left since its last writes, then writes every page
 * left meanwhile, one at a time, each once however often it was left. So a page the user goes
 * straight back to is usually shown from its bitmap rather than wait for the write; the view has
 * taken the bitmap off the shelf by then, and nothing is written. While a page is written its
 * bitmap is off the shelf, so no view draws into it. The files of a page deleted meanwhile are
 * removed again.
 *
 * At startup it deletes the thumbnails of deleted pages and the old thumbnail folders. A singleton,
 * so the pages left last are taken care of after the editor closes too.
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

    /** The pages left, in batches, once their edits are saved. For the thumbnail queue only. */
    val pagesLeft: ReceiveChannel<List<String>> = _pagesLeft

    init {
        scope.launch {
            deleteLegacyPreviews(context.filesDir)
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
            for (pageId in pageIds) write(pageId)
            saveAll()
            _pagesLeft.trySend(pageIds)
        }
    }

    private suspend fun write(pageId: String) {
        val borrowed = pageDataManager.takeBitmapToSave(pageId) ?: return
        val (bitmap, viewport) = borrowed
        // Off the shelf, the bitmap is drawn into no more: it shows the page as it is now.
        val capturedAtMs = System.currentTimeMillis()
        try {
            val sheet = appRepository.pageRepository.getById(pageId)?.sheet
            if (canSavePreview(viewport, sheet, bitmap.width, bitmap.height)) {
                saveHQPagePreview(context, bitmap, pageId, viewport, capturedAtMs)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e("Writing the preview of page $pageId failed: ${e.message}", e)
        } finally {
            pageDataManager.putBack(pageId, borrowed)
        }
        // Deleting a page removes its files after removing its record, so whichever runs second
        // removes them.
        try {
            if (appRepository.pageRepository.getById(pageId) == null) deletePagePreviews(context, pageId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w("Checking whether page $pageId still exists failed: ${e.message}")
        }
    }

    // Pages deleted with their notebook or folder, or by a sync, leave their thumbnails behind.
    private suspend fun deleteFilesOfMissingPages() {
        try {
            val folders = thumbnailFolders(context.cacheDir)
            deleteFoldersOfMissingPages(folders, appRepository.pageRepository.getAllIds().toHashSet())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w("Deleting the previews of deleted pages failed: ${e.message}")
        }
    }

    // On a failure the thumbnail shows the saved content; a card's check catches up later.
    private suspend fun saveAll() {
        try {
            pageSaver.saveAll().onError { log.w("Saving the pages left failed: ${it.userMessage}") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w("Saving the pages left failed: ${e.message}")
        }
    }

    private companion object {
        const val SAVE_DELAY_MS = 2_000L
    }
}
