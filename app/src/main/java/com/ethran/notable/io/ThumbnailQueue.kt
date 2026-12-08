package com.ethran.notable.io

import android.content.Context
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.PageSaver
import com.ethran.notable.data.events.AppEvent
import com.ethran.notable.data.events.AppEventBus
import com.ethran.notable.di.ApplicationScope
import com.ethran.notable.di.IoDispatcher
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.onError
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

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
 * [request] is silent, as cards call it all the time; [enqueue] shows progress (imports). Pages the
 * editor leaves ([pageLeft]) and their neighbours ([requestAhead]) get a full-width thumbnail for
 * their first paint, once the editor has settled and their edits are saved.
 *
 * At startup it deletes the thumbnails of deleted pages and the old preview folders.
 */
@Singleton
class ThumbnailQueue @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @param:ApplicationScope private val applicationScope: CoroutineScope,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val thumbnailGenerator: ThumbnailGenerator,
    private val appEventBus: AppEventBus,
    private val appRepository: AppRepository,
    private val pageSaver: PageSaver,
) {
    private val log = ShipBook.getLogger("ThumbnailQueue")

    // All guarded by [lock].
    private val lock = Any()
    // Pages waiting, each with whether its thumbnail is wanted at full width.
    private val pending = LinkedHashMap<String, Boolean>()
    private var foregroundPage: String? = null
    private var running: String? = null
    private var runningFullWidth = false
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

    // Since the last hand-over, in order: pages left, whose edits are saved first, and their
    // neighbours. Both guarded by [visited].
    private val visited = LinkedHashSet<String>()
    private val ahead = LinkedHashSet<String>()
    private val visitedAdded = Channel<Unit>(Channel.CONFLATED)

    // Pages left whose save failed, handed over after the next save. Only for [renderVisitedPages].
    private var unsaved = emptyList<String>()

    init {
        applicationScope.launch(ioDispatcher) {
            while (true) {
                wake.receive()
                while (true) {
                    val (pageId, fullWidth) = takeNext() ?: break
                    process(pageId, fullWidth)
                }
            }
        }
        applicationScope.launch(ioDispatcher) { renderVisitedPages() }
        applicationScope.launch(ioDispatcher) { cleanUp() }
    }

    /** [pageId] was left by the editor: its thumbnail is rendered at full width once it is saved. */
    fun pageLeft(pageId: String) {
        synchronized(visited) { visited += pageId }
        visitedAdded.trySend(Unit)
    }

    /**
     * [pageIds] are next to the page shown: rendered at full width too, so a page turn is sharp.
     * From their saved content: a neighbour with edits was left, and is rendered again once saved.
     */
    fun requestAhead(pageIds: List<String>) {
        if (pageIds.isEmpty()) return
        synchronized(visited) { ahead += pageIds }
        visitedAdded.trySend(Unit)
    }

    // Once per visit rather than at every save while a page is edited: after the editor has
    // settled ([SETTLE_DELAY]). Pages left are handed over only once saved, or the thumbnail would
    // show the content before the edits and nothing would ask for it again. After a failed save,
    // the pages it wrote anyway (another page failed) go on; the rest wait for the next try.
    private suspend fun renderVisitedPages() {
        while (true) {
            visitedAdded.receive()
            delay(SETTLE_DELAY)
            val (left, next) = synchronized(visited) {
                (visited.toList() to ahead.toList()).also { visited.clear(); ahead.clear() }
            }
            val toSave = (unsaved + left).distinct()
            if (toSave.isNotEmpty()) {
                if (saveAll()) {
                    unsaved = emptyList()
                    add(toSave, track = false, fullWidth = true)
                } else {
                    val (waiting, saved) = toSave.partition(pageSaver::hasUnsavedEdits)
                    if (saved.isNotEmpty()) add(saved, track = false, fullWidth = true)
                    unsaved = waiting
                    if (waiting.isNotEmpty()) visitedAdded.trySend(Unit)
                }
            }
            if (next.isNotEmpty()) add(next, track = false, fullWidth = true)
        }
    }

    /** Saves every page's edits. Returns whether it did. */
    private suspend fun saveAll(): Boolean = try {
        pageSaver.saveAll().onError { log.w("Saving the pages left failed: ${it.userMessage}") } is AppResult.Success
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.w("Saving the pages left failed: ${e.message}")
        false
    }

    // Deletes the old preview folders, and the thumbnails of pages deleted with their notebook or
    // folder, or by a sync. A failure only leaves files behind.
    private suspend fun cleanUp() {
        try {
            deleteLegacyPreviews(context.filesDir)
            val folders = thumbnailFolders(context.cacheDir)
            if (folders.isEmpty()) return
            deleteFoldersOfMissingPages(folders, appRepository.pageRepository.getAllIds().toHashSet())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w("Deleting old previews and the thumbnails of deleted pages failed: ${e.message}")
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
            if (pageId == running) runAgain = true else pending.putIfAbsent(pageId, false)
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
     * Deletes [broken] if it is still the version shown for [pageId], then renders it again.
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

    private fun add(pageIds: List<String>, track: Boolean, fullWidth: Boolean = false) {
        synchronized(lock) {
            if (track && tracked.isEmpty()) {
                trackedTotal = 0
                trackedReady = 0
                trackedFailed = 0
            }
            var added = false
            for (pageId in pageIds) {
                if (pageId.isBlank()) continue
                if (pageId == running) {
                    runAgain = true
                    runningFullWidth = runningFullWidth || fullWidth
                } else {
                    pending[pageId] = pending[pageId] == true || fullWidth
                }
                if (track && tracked.add(pageId)) {
                    trackedTotal++
                    added = true
                }
            }
            if (added) showProgressLocked(throttled = false)
        }
        wake.trySend(Unit)
    }

    private fun takeNext(): Pair<String, Boolean>? = synchronized(lock) {
        val pageId = foregroundPage ?: pending.keys.firstOrNull() ?: return null
        foregroundPage = null
        running = pageId
        runningFullWidth = pending.remove(pageId) == true
        runAgain = false
        pageId to runningFullWidth
    }

    private suspend fun process(pageId: String, fullWidth: Boolean) {
        val result = try {
            thumbnailGenerator.ensureThumbnail(pageId, fullWidth)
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
                pending[pageId] = pending[pageId] == true || runningFullWidth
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
        val SETTLE_DELAY = 2.seconds
    }
}
