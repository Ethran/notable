package com.ethran.notable.io

import com.ethran.notable.data.PagePreviewStore
import com.ethran.notable.data.events.AppEvent
import com.ethran.notable.data.events.AppEventBus
import com.ethran.notable.di.ApplicationScope
import com.ethran.notable.di.IoDispatcher
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** For composables and views, which Hilt doesn't inject. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface ThumbnailQueueEntryPoint {
    fun thumbnailQueue(): ThumbnailQueue
}

/**
 * Checks and renders thumbnails one page at a time. The latest foreground request goes next.
 * Other pages wait in request order, with duplicate requests merged. A page asked for again
 * during its render, or changed meanwhile ([ThumbnailResult.SUPERSEDED]), is checked once more.
 *
 * [request] is silent, as cards call it all the time; [enqueue] shows progress (imports).
 */
@Singleton
class ThumbnailQueue @Inject constructor(
    @param:ApplicationScope private val applicationScope: CoroutineScope,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val thumbnailGenerator: ThumbnailGenerator,
    private val appEventBus: AppEventBus,
    pagePreviewStore: PagePreviewStore,
) {
    private val log = ShipBook.getLogger("ThumbnailQueue")

    // All guarded by [lock].
    private val lock = Any()
    private val pending = LinkedHashSet<String>()
    private var foregroundPage: String? = null
    private var running: String? = null
    private var runAgain = false
    // Pages of [enqueue] not done yet, and the progress shown for them.
    private val tracked = HashSet<String>()
    private var trackedTotal = 0
    private var trackedReady = 0
    private var trackedFailed = 0
    private var lastProgressMs = 0L

    private val wake = Channel<Unit>(Channel.CONFLATED)

    // The thumbnail files [repair]ed. A file of a later revision has another name.
    private val repaired = ConcurrentHashMap.newKeySet<String>()

    init {
        applicationScope.launch(ioDispatcher) {
            while (true) {
                wake.receive()
                while (true) {
                    val pageId = takeNext() ?: break
                    process(pageId)
                }
            }
        }
        // A page's thumbnail is rendered once it is left, after its edits are committed: once per
        // visit rather than at every save while it is edited.
        applicationScope.launch(ioDispatcher) {
            for (pageIds in pagePreviewStore.pagesLeft) add(pageIds, track = false)
        }
    }

    /** Makes sure [pageId]'s thumbnail shows its committed content, without showing progress. */
    fun request(pageId: String) {
        add(listOf(pageId), track = false)
    }

    /** Moves the user's latest preview target ahead of queued work. */
    fun requestForeground(pageId: String) {
        if (pageId.isBlank()) return
        synchronized(lock) {
            if (pageId == running) runAgain = true else pending += pageId
            foregroundPage = pageId
        }
        wake.trySend(Unit)
    }

    /** The thumbnail to show for [pageId], null while it has none. Collecting it [request]s a check. */
    fun thumbnail(pageId: String): Flow<Thumbnail?> = flow {
        val shown = thumbnailGenerator.thumbnail(pageId)
        request(pageId)
        emitAll(shown)
    }.flowOn(ioDispatcher)

    /** The same versioned thumbnail used by cards, for a one-off decode off the main thread. */
    internal fun shownThumbnail(pageId: String): Thumbnail? = thumbnailGenerator.thumbnail(pageId).value

    /**
     * Deletes [broken], the thumbnail of [pageId] that could not be decoded, and renders it again.
     * Once per file however many cards show it, so a render that keeps failing is not repeated.
     */
    fun repair(pageId: String, broken: Thumbnail) {
        val path = broken.file.path
        if (path in repaired) return
        applicationScope.launch(ioDispatcher) {
            if (path !in repaired && thumbnailGenerator.discard(pageId, broken) && repaired.add(path)) {
                log.i("Thumbnail of page $pageId could not be decoded (${broken.file.name}), rendering it again")
                request(pageId)
            }
        }
    }

    /** As [request] for each of [pageIds], showing progress until they are all done. */
    fun enqueue(pageIds: List<String>) {
        add(pageIds, track = true)
    }

    private fun add(pageIds: List<String>, track: Boolean) {
        synchronized(lock) {
            if (track && tracked.isEmpty()) {
                trackedTotal = 0
                trackedReady = 0
                trackedFailed = 0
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
        val next = foregroundPage ?: pending.firstOrNull() ?: return null
        foregroundPage = null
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
                when (result) {
                    ThumbnailResult.CURRENT, ThumbnailResult.PUBLISHED -> trackedReady++
                    null -> trackedFailed++
                    ThumbnailResult.PAGE_GONE, ThumbnailResult.SUPERSEDED -> Unit
                }
                if (tracked.isEmpty()) finishProgressLocked() else showProgressLocked(throttled = true)
            }
        }
    }

    private fun showProgressLocked(throttled: Boolean) {
        val now = System.currentTimeMillis()
        if (throttled && now - lastProgressMs < PROGRESS_INTERVAL_MS) return
        lastProgressMs = now
        appEventBus.tryEmit(AppEvent.PreviewBackfillProgress(current = trackedTotal - tracked.size, total = trackedTotal))
    }

    private fun finishProgressLocked() {
        appEventBus.tryEmit(
            AppEvent.PreviewBackfillCompleted(current = trackedReady, total = trackedTotal, failed = trackedFailed)
        )
    }

    private companion object {
        const val PROGRESS_INTERVAL_MS = 300L
    }
}
