package com.ethran.notable.io

import android.content.Context
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.PageSaver
import com.ethran.notable.data.events.AppEvent
import com.ethran.notable.data.events.AppEventBus
import com.ethran.notable.di.ApplicationScope
import com.ethran.notable.di.IoDispatcher
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import java.io.File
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
 * Renders thumbnails one page at a time: the latest foreground request first, then other requests
 * in order, then the editor's neighbours. A page asked for again during its render is checked once
 * more.
 *
 * Editor work ([pageLeft], [requestAhead]) is admitted only while the editor is settled, no page
 * left or shown for [SETTLE_DELAY], and only for pages without unsaved edits.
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
    private data class Request(val pageId: String, val fullWidth: Boolean)

    private val log = ShipBook.getLogger("ThumbnailQueue")

    // All guarded by [lock].
    private val lock = Any()
    // Pages waiting, each with whether its thumbnail is wanted at full width.
    private val pending = LinkedHashMap<String, Boolean>()
    private val aheadPending = LinkedHashSet<String>()
    private var nextNeighbours = emptyList<String>()
    private var foregroundPage: String? = null
    private var running: Request? = null
    private var runAgain = false
    // Pages of [enqueue] not done yet, and the progress shown for them.
    private val tracked = HashSet<String>()
    private var trackedTotal = 0
    private var trackedReady = 0
    private var trackedFailed = 0
    private var lastProgressMs = 0L

    private val wake = Channel<Unit>(Channel.CONFLATED)

    // The thumbnail files [repair]ed, by path and modification time, so a file rendered again at the
    // same path can be repaired again. The latest [REPAIRED_KEPT]. Guarded by itself.
    private val repaired = LinkedHashSet<String>()

    private val leftPages = LinkedHashSet<String>()
    private val waitingForSave = LinkedHashSet<String>()
    // Each page left or shown is a new editor turn; its number is sent, under the lock, to settle.
    private val editorWork = Channel<Long>(Channel.CONFLATED)
    private var editorTurn = 0L
    private var editorSettled = true

    @OptIn(FlowPreview::class)
    private suspend fun settleEditorWork() {
        editorWork.receiveAsFlow().debounce(SETTLE_DELAY).collect { turn ->
            synchronized(lock) {
                // A newer turn came in meanwhile; its own signal settles it.
                if (turn != editorTurn) return@collect
                editorSettled = true
                waitingForSave += leftPages
                leftPages.clear()
                aheadPending += nextNeighbours.filterNot(pageSaver::hasUnsavedEdits)
                nextNeighbours = emptyList()
                admitCommittedPagesLocked()
            }
            wake.trySend(Unit)
        }
    }

    init {
        applicationScope.launch(ioDispatcher) {
            for (signal in wake) {
                while (true) process(takeNext() ?: break)
            }
        }
        applicationScope.launch(ioDispatcher) { settleEditorWork() }
        applicationScope.launch(ioDispatcher, start = CoroutineStart.UNDISPATCHED) {
            pageSaver.saves.collect {
                synchronized(lock) { if (editorSettled) admitCommittedPagesLocked() }
                wake.trySend(Unit)
            }
        }
        applicationScope.launch(ioDispatcher) { cleanUp() }
    }

    /** Renders the page at full width after the editor settles and the saver commits its edits. */
    fun pageLeft(pageId: String) {
        synchronized(lock) {
            leftPages += pageId
            startEditorTurnLocked()
        }
    }

    /** Replaces queued neighbour work with the neighbours of the latest shown page. */
    fun requestAhead(pageIds: List<String>) {
        synchronized(lock) {
            aheadPending.clear()
            nextNeighbours = pageIds
            startEditorTurnLocked()
        }
    }

    private fun startEditorTurnLocked() {
        editorSettled = false
        editorWork.trySend(++editorTurn)
    }

    private fun admitCommittedPagesLocked() {
        val pages = waitingForSave.iterator()
        while (pages.hasNext()) {
            val pageId = pages.next()
            if (!pageSaver.hasUnsavedEdits(pageId)) {
                enqueueLocked(pageId, fullWidth = true)
                pages.remove()
            }
        }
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

    /** As [request] for each of [pageIds], in one go. */
    fun request(pageIds: List<String>) {
        add(pageIds, track = false)
    }

    /** Moves the user's latest preview target ahead of queued work. */
    fun requestForeground(pageId: String) {
        if (pageId.isBlank()) return
        synchronized(lock) {
            enqueueLocked(pageId, fullWidth = false)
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
        repair(pageId, broken.file, broken, fullWidth = false)
    }

    internal fun repair(pageId: String, file: File, expected: Thumbnail?, fullWidth: Boolean) {
        applicationScope.launch(ioDispatcher) {
            val written = "${file.path}@${file.lastModified()}"
            if (synchronized(repaired) { written in repaired }) return@launch
            if (thumbnailGenerator.discard(pageId, file, expected) && firstRepair(written)) {
                log.i("Thumbnail of page $pageId could not be decoded (${file.name}), rendering it again")
                add(listOf(pageId), track = false, fullWidth = fullWidth)
            }
        }
    }

    private fun firstRepair(written: String): Boolean = synchronized(repaired) {
        repaired.add(written).also { if (repaired.size > REPAIRED_KEPT) repaired.remove(repaired.first()) }
    }

    /** As [request] for each of [pageIds], showing progress until they are all done. */
    fun enqueue(pageIds: List<String>) {
        add(pageIds, track = true)
    }

    private fun add(pageIds: List<String>, track: Boolean, fullWidth: Boolean = false) {
        if (pageIds.isEmpty()) return
        synchronized(lock) {
            if (track && tracked.isEmpty()) {
                trackedTotal = 0
                trackedReady = 0
                trackedFailed = 0
            }
            var added = false
            for (pageId in pageIds) {
                if (pageId.isBlank()) continue
                enqueueLocked(pageId, fullWidth)
                if (track && tracked.add(pageId)) {
                    trackedTotal++
                    added = true
                }
            }
            if (added) showProgressLocked(throttled = false)
        }
        wake.trySend(Unit)
    }

    private fun enqueueLocked(pageId: String, fullWidth: Boolean) {
        val active = running
        if (active?.pageId == pageId) {
            runAgain = true
            if (fullWidth && !active.fullWidth) running = active.copy(fullWidth = true)
        } else {
            pending[pageId] = fullWidth || pending[pageId] == true
        }
    }

    private fun takeNext(): Request? = synchronized(lock) {
        val pageId = foregroundPage ?: pending.keys.firstOrNull() ?: aheadPending.firstOrNull() ?: return null
        foregroundPage = null
        runAgain = false
        val neighbour = aheadPending.remove(pageId)
        Request(pageId, pending.remove(pageId) == true || neighbour).also { running = it }
    }

    private suspend fun process(request: Request) {
        val (pageId, fullWidth) = request
        val result = try {
            thumbnailGenerator.ensureThumbnail(pageId, fullWidth)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Not retried here: a later request tries again.
            log.e("Thumbnail of page $pageId failed: ${e.message}", e)
            null
        } catch (e: OutOfMemoryError) {
            // A big page: the worker must outlive any page.
            log.e("Thumbnail of page $pageId failed: out of memory", e)
            null
        }
        synchronized(lock) {
            val retryFullWidth = running?.fullWidth == true
            running = null
            if (runAgain || result == ThumbnailResult.SUPERSEDED) {
                enqueueLocked(pageId, retryFullWidth)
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
        const val REPAIRED_KEPT = 256
        val SETTLE_DELAY = 2.seconds
    }
}
