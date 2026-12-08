package com.ethran.notable.data

import android.content.Context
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
 * Hands the pages the editor leaves to the thumbnail queue, once their edits are saved: the queue
 * renders a page's thumbnail at the screen's width once it is left
 * ([com.ethran.notable.io.ThumbnailBackfillQueue]), not at every save while it is edited. The pages
 * next to the one shown go along ([requestAhead]), so a page turn starts from a sharp picture;
 * only pages near those visited get one, not every page of a notebook.
 *
 * It waits [SAVE_DELAY_MS] after the first page left since its last hand-over, saves every edit,
 * then hands over every page left meanwhile, each once however often it was left. A page the user
 * goes straight back to is shown from its bitmap in memory; one whose content didn't change is not
 * rendered again ([com.ethran.notable.io.PictureKey]).
 *
 * Once per process it also deletes the files of pages deleted since, and those of old layouts.
 * A singleton, so the pages left last are handed over after the editor closes too.
 */
@Singleton
class PagePreviewStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val appRepository: AppRepository,
    private val pageSaver: PageSaver,
) {
    private val log = ShipBook.getLogger("PagePreviewStore")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Pages left, and pages next to the one shown, since the last hand-over, in the order they were
    // reported. Guarded by itself.
    private val requests = LinkedHashSet<String>()
    private val requested = Channel<Unit>(Channel.CONFLATED)
    private val _pagesLeft = Channel<List<String>>(Channel.UNLIMITED)

    /**
     * The pages left and those next to the one shown, in batches, once the editor has settled on
     * another page ([SAVE_DELAY_MS]) and their edits are saved, for one consumer, the thumbnail
     * queue: a page's thumbnail is rendered once it is left, not at every save while
     * it is edited. Kept until taken, so none is lost however late it starts.
     */
    val pagesLeft: ReceiveChannel<List<String>> = _pagesLeft

    init {
        scope.launch {
            deleteLegacyPreviews(context.filesDir)
            deleteFilesOfMissingPages()
            handOverPagesLeft()
        }
    }

    /** Reports [pageId] left by the editor, whose bitmap the view has just put on the shelf. */
    fun request(pageId: String) = requestAll(listOf(pageId))

    /**
     * Reports [pageIds], the pages next to the one shown, to get their thumbnail at the screen's
     * width by the time they are turned to. One whose thumbnail is current at that width costs
     * only a check.
     */
    fun requestAhead(pageIds: List<String>) = requestAll(pageIds)

    private fun requestAll(pageIds: List<String>) {
        if (pageIds.isEmpty()) return
        synchronized(requests) { requests += pageIds }
        requested.trySend(Unit)
    }

    private suspend fun handOverPagesLeft() {
        while (true) {
            requested.receive()
            delay(SAVE_DELAY_MS.milliseconds)
            val pageIds = synchronized(requests) { requests.toList().also { requests.clear() } }
            saveAll()
            _pagesLeft.trySend(pageIds)
        }
    }

    // Deleting pages along with their notebook, folder or by a sync leaves their files; they go here,
    // once per process.
    private suspend fun deleteFilesOfMissingPages() {
        try {
            val folders = thumbnailFolders(context.filesDir)
            deleteFoldersOfMissingPages(folders, appRepository.pageRepository.getAllIds().toHashSet())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w("Deleting the previews of deleted pages failed: ${e.message}")
        }
    }

    // Saves every edit made so far. On a failure the committed content is rendered; a card's check
    // catches up later. A failed save is returned; only an unexpected one is thrown.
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
