package com.ethran.notable.io

import com.ethran.notable.data.PagePreviewStore
import com.ethran.notable.data.PageSaver
import com.ethran.notable.data.events.AppEvent
import com.ethran.notable.data.events.AppEventBus
import com.ethran.notable.di.ApplicationScope
import com.ethran.notable.di.IoDispatcher
import com.ethran.notable.utils.onError
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one way to get thumbnails rendered: pages are checked and rendered one at a time, in the
 * order asked for, each once however often it is asked for while it waits. A page asked for again
 * while it is rendered is rendered once more afterwards, as is one that changed meanwhile
 * ([ThumbnailResult.SUPERSEDED]), so the last request always gets the newest content.
 *
 * [request] is silent: cards and page leaves use it all the time, and a current thumbnail costs only a
 * check. [enqueue] is for asks the user made or waits on (a whole notebook, an import) and shows
 * progress for them.
 */
@Singleton
class ThumbnailBackfillQueue @Inject constructor(
    @param:ApplicationScope private val applicationScope: CoroutineScope,
    @param:IoDispatcher ioDispatcher: CoroutineDispatcher,
    private val thumbnailGenerator: ThumbnailGenerator,
    private val appEventBus: AppEventBus,
    pageSaver: PageSaver,
    pagePreviewStore: PagePreviewStore,
) {
    private val log = ShipBook.getLogger("ThumbnailBackfillQueue")

    // All guarded by [lock].
    private val lock = Any()
    private val pending = LinkedHashSet<String>()
    private var running: String? = null
    private var runAgain = false
    // Pages of [enqueue] not done yet, and the progress shown for them.
    private val tracked = HashSet<String>()
    private var trackedTotal = 0
    private var trackedDone = 0
    private var lastProgressMs = 0L

    private val wake = Channel<Unit>(Channel.CONFLATED)

    init {
        applicationScope.launch(ioDispatcher) {
            while (true) {
                wake.receive()
                while (true) process(takeNext() ?: break)
            }
        }
        // A page's thumbnail is rendered once it is left, after its edits are committed: once per
        // visit rather than at every save while it is edited.
        applicationScope.launch(ioDispatcher) {
            for (pageIds in pagePreviewStore.pagesLeft) {
                // On a failure the committed content is rendered; a card's check catches up later.
                // A failed save is returned; only an unexpected one is thrown.
                try {
                    pageSaver.saveAll().onError {
                        log.w("Saving before rendering thumbnails failed: ${it.userMessage}")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.w("Saving before rendering thumbnails failed: ${e.message}")
                }
                add(pageIds, track = false)
            }
        }
    }

    /** Makes sure [pageId]'s thumbnail shows its committed content, without showing progress. */
    fun request(pageId: String) {
        add(listOf(pageId), track = false)
    }

    /** As [request] for each of [pageIds], showing progress until they are all done. */
    fun enqueue(pageIds: List<String>) {
        add(pageIds, track = true)
    }

    private fun add(pageIds: List<String>, track: Boolean) {
        synchronized(lock) {
            if (track && tracked.isEmpty()) {
                trackedTotal = 0
                trackedDone = 0
            }
            var added = false
            for (pageId in pageIds) {
                if (pageId.isBlank()) continue
                if (pageId == running) runAgain = true else pending += pageId
                if (track && tracked.add(pageId)) {
                    trackedTotal++
                    added = true
                }
            }
            if (added) showProgressLocked(throttled = false)
        }
        wake.trySend(Unit)
    }

    private fun takeNext(): String? = synchronized(lock) {
        val next = pending.firstOrNull() ?: return null
        pending.remove(next)
        running = next
        runAgain = false
        next
    }

    private suspend fun process(pageId: String) {
        val result = try {
            thumbnailGenerator.ensureThumbnail(pageId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Not retried here: a later request tries again. Errors too (out of memory on a big
            // page): the worker must outlive any page.
            log.e("Thumbnail of page $pageId failed: ${e.message}", e)
            null
        }
        synchronized(lock) {
            running = null
            if (runAgain || result == ThumbnailResult.SUPERSEDED) {
                pending += pageId
                return
            }
            if (tracked.remove(pageId)) {
                trackedDone++
                if (tracked.isEmpty()) finishProgressLocked() else showProgressLocked(throttled = true)
            }
        }
    }

    private fun showProgressLocked(throttled: Boolean) {
        val now = System.currentTimeMillis()
        if (throttled && now - lastProgressMs < PROGRESS_INTERVAL_MS) return
        lastProgressMs = now
        appEventBus.tryEmit(AppEvent.PreviewBackfillProgress(current = trackedDone, total = trackedTotal))
    }

    private fun finishProgressLocked() {
        val done = trackedDone
        val total = trackedTotal
        // A short delay, so the full count is seen before "done".
        applicationScope.launch {
            delay(COMPLETED_DELAY_MS)
            appEventBus.tryEmit(AppEvent.PreviewBackfillCompleted(current = done, total = total))
        }
    }

    private companion object {
        const val PROGRESS_INTERVAL_MS = 300L
        const val COMPLETED_DELAY_MS = 100L
    }
}
