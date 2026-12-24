package com.ethran.notable.data

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Debug
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import com.ethran.notable.BuildConfig
import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.CountedTile
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.db.PageWithData
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.TileDao
import com.ethran.notable.data.db.toPlacedTile
import com.ethran.notable.data.db.withNormalizedPressure
import com.ethran.notable.data.db.getBackgroundType
import com.ethran.notable.data.events.AppEvent
import com.ethran.notable.data.events.AppEventBus
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.BackgroundType.AutoPdf.getPage
import com.ethran.notable.data.tiles.InkBounds
import com.ethran.notable.data.tiles.OVERVIEW_ZOOM
import com.ethran.notable.data.tiles.PlacedTile
import com.ethran.notable.data.tiles.SCROLL_VELOCITY_RESET_MS
import com.ethran.notable.data.tiles.TileRect
import com.ethran.notable.data.tiles.intersects
import com.ethran.notable.data.tiles.keptBounds
import com.ethran.notable.data.tiles.pickPreviewPlan
import com.ethran.notable.data.tiles.pickViewTiles
import com.ethran.notable.data.tiles.previewLookaheadBounds
import com.ethran.notable.data.tiles.tilesToDrop
import com.ethran.notable.data.tiles.wantedBounds
import com.ethran.notable.data.tiles.warmPreviewOrder
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.drawing.backgroundRenderWidth
import com.ethran.notable.editor.utils.strokeTouchesRect
import com.ethran.notable.io.TilePreviews
import com.ethran.notable.io.canonicalPath
import com.ethran.notable.io.previewArea
import com.ethran.notable.io.isReceivedFile
import com.ethran.notable.receiver.IfCurrent
import com.ethran.notable.screenLongSide
import com.ethran.notable.screenShortSide
import com.ethran.notable.utils.ensureNotMainThread
import com.ethran.notable.utils.logCallStack
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.ref.SoftReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.max


/** What a page wants to draw, independently of whether it has a bitmap in the pool. */
private data class BackgroundRender(val path: String, val pageNumber: Int, val width: Int)

private class BackgroundVersion(val number: Long, val publishIfCurrent: IfCurrent? = null) {
    /** Runs [block] if this version is still current; returns whether it ran. */
    @IgnorableReturnValue
    fun publish(block: () -> Unit): Boolean = publishIfCurrent?.invoke(block) ?: run { block(); true }
}

private data class BackgroundDecode(val source: BackgroundPage, val width: Int, val version: BackgroundVersion)

/**
 * All in-memory state for a single cached page, owned by [PageDataManager] behind its single
 * [PageDataManager.lock]. One object per page, so a page's fields can't disagree with each other.
 *
 * Nullable collections: null == not loaded, empty list == loaded-but-empty.
 */
private class PageCacheEntry(val pageId: String) {
    // Replaced on every change, never modified in place: readers keep the list they got without
    // holding the lock.
    var strokes: List<Stroke>? = null
    var images: List<Image>? = null

    // The page's updatedAt in the database that [strokes] and [images] match, unsaved edits aside.
    // Null if not known.
    var cachedContentUpdatedAt: Long? = null

    // Resident bytes of strokes+images only (backgrounds and windowed bitmaps excluded).
    var sizeBytes: Long = 0L
    var sizeComputed: Boolean = false

    // Pre-load estimate that admitted this page; kept for the estimate/actual calibration log.
    var estimateBytes: Long = 0L

    var loadJob: Job? = null

    // Changes saved since this entry's load began reading its rows, which may not have them; null
    // while no load is reading. Filled by [PageDataManager.finishSaving].
    var savedWhileLoading: PageChanges? = null

    var tiles: List<PlacedTile>? = null
    val loadedTiles = HashSet<String>()
    val strokeTile = HashMap<String, String>()

    // Tiles some of whose strokes left them since they were tiled: they load and stay, with no preview.
    val dirtyTiles = HashSet<String>()
    val tileReads = ArrayList<PageChanges>()
    val tileReadMutex = Mutex()
    var shownArea: Rect? = null
    var shownZoom: Float = 1f
    var shownAtMs: Long = 0L
    var scrollVelocityX: Float = 0f
    var scrollVelocityY: Float = 0f
    var tileLoadJob: Job? = null
    var wholePageUsers = 0

    fun updateShown(shown: Rect, zoom: Float, nowMs: Long, immediate: Boolean) {
        val prev = shownArea
        val dt = nowMs - shownAtMs
        if (prev == null || immediate || dt !in 1L..SCROLL_VELOCITY_RESET_MS) {
            scrollVelocityX = 0f
            scrollVelocityY = 0f
        } else {
            val dx = (shown.left + shown.right - prev.left - prev.right) / 2f
            val dy = (shown.top + shown.bottom - prev.top - prev.bottom) / 2f
            scrollVelocityX = smoothVelocity(scrollVelocityX, dx / dt)
            scrollVelocityY = smoothVelocity(scrollVelocityY, dy / dt)
        }
        shownArea = Rect(shown)
        shownZoom = zoom
        shownAtMs = nowMs
    }

    private fun smoothVelocity(prev: Float, instant: Float): Float =
        if (prev == 0f || (prev > 0f) != (instant > 0f)) instant else (prev + instant) / 2f

    val complete: Boolean get() = tiles?.all { it.inkBounds == null || it.id in loadedTiles } ?: true

    /** Takes [strokeIds], edited, out of their tiles, which become dirty. */
    fun untile(strokeIds: Collection<String>) {
        for (id in strokeIds) strokeTile.remove(id)?.let { dirtyTiles += it }
    }

    /** The tiles with ink whose strokes are not loaded and that a preview can stand for. */
    fun previewableTiles(): List<PlacedTile> =
        if (!loaded) emptyList()
        else tiles.orEmpty().filter { it.inkBounds != null && it.id !in loadedTiles && it.id !in dirtyTiles }

    var backgroundRequest: BackgroundRender? = null
    var backgroundSource: BackgroundPage? = null
    var backgroundJob: Job? = null
    var failedBackground: CachedBackground? = null
    var checkBackgroundAfter: Long = 0

    // The page follows its background file (its notebook observes it), so each file rendered for
    // it is watched. Set by the background's load.
    var followsBackgroundFile: Boolean = false

    // Native (dotted/lined/blank) backgrounds have no bitmap; caching this lets
    // ensureBackgroundLoaded skip a pointless reload. null = not yet known.
    var backgroundIsNative: Boolean? = null

    // Windowed screen bitmap; SoftReference so ART can reclaim it under pressure.
    var bitmap: SoftReference<Bitmap>? = null

    // The viewport [bitmap] shows.
    var bitmapViewport: PageViewport? = null
    var bitmapBackground: BackgroundFrame? = null

    // LRU stamp; bumped on genuine access.
    var lastAccessSeq: Long = 0L

    val loaded: Boolean get() = strokes != null && images != null && sizeComputed

    fun finishContentLoad(readUpdatedAt: Long) {
        // Saved edits merged into the loaded rows may have moved the page past this timestamp.
        cachedContentUpdatedAt = readUpdatedAt.takeUnless { savedWhileLoading?.hasEdits == true }
        savedWhileLoading = null
    }
}

/** A page's updatedAt just [before] and [after] a save wrote its edits. */
internal data class PageSaveTimestamps(val before: Long, val after: Long)

/**
 * Changes to one page that are not in the database yet: the latest version of each changed stroke
 * and image by id, or null for one that was removed. Only the outcome per id is kept, so edits that
 * touch the same ids repeatedly — a page cut and its undo, a move — reduce to their result, and
 * writing them doesn't depend on the order the edits were made in.
 *
 * Guarded by [PageDataManager]'s lock while it collects edits. Once handed to [PageSaver] by
 * [PageDataManager.takeUnsaved] it is only read, until [PageDataManager.finishSaving].
 */
internal class PageChanges {
    val strokes = HashMap<String, Stroke?>()
    val images = HashMap<String, Image?>()

    /** Position to persist, or null if unchanged. Not an edit: it doesn't advance edit timestamps. */
    var position: IntOffset? = null

    /** Whether strokes or images changed, not only the position. */
    val hasEdits: Boolean get() = strokes.isNotEmpty() || images.isNotEmpty()

    /** When strokes or images last changed, in epoch millis; 0 if they didn't. */
    var editedAtMs: Long = 0

    /** Adds [newer] on top of these changes; where both changed an id, [newer] wins. */
    fun putAll(newer: PageChanges) {
        strokes.putAll(newer.strokes)
        images.putAll(newer.images)
        newer.position?.let { position = it }
        editedAtMs = max(editedAtMs, newer.editedAtMs)
    }
}

// How long the hint that a background file changed stays up.
private const val FILE_CHANGED_HINT_MS = 4000

// How many times a background is rendered while its file keeps changing during the render.
private const val BACKGROUND_RECHECK_MS = 500L
private const val MAX_BACKGROUND_RENDERS = 3

// Cache manager companion object
@Singleton
class PageDataManager @Inject constructor(
    private val appRepository: AppRepository,
    private val appEventBus: AppEventBus,
    private val backgroundFileWatcher: BackgroundFileWatcher,
    private val tilePreviews: TilePreviews,
) {
    val log = ShipBook.getLogger("PageDataManager")

    /**
     * Single lock for all cached page state ([entries], [entriesTotalBytes], [backgroundCache],
     * per-entry fields, [held], and the unsaved edits in [unsaved] and [saving]). A plain monitor
     * (not a suspending Mutex) so hot non-suspend accessors (drawing, selection) can take it.
     *
     * **Invariant: nothing blocking or re-entrant runs inside `synchronized(lock)`.**
     * The drawing thread blocks on this monitor, so anything slow or re-entrant held across it is a
     * jank source or a deadlock waiting to happen. Inside the lock there must be no:
     * - suspend calls — DB reads and cost estimation run outside, only their results are stored;
     * - filesystem or syscall work — see [BackgroundFileWatcher], called with the lock released;
     * - Compose snapshot commits — they run Compose's global write observers and can wake the
     *   recomposer;
     * - other locks;
     * - remote logging above `log.d` — `log.w`/`log.e`/`log.i` reach ShipBook. Decide under the
     *   lock, report after; see the over-budget path in [getOrStartLoadingJob] and
     *   [validatePageDataLoaded], which classifies under the lock and repairs outside it.
     *
     * What *is* allowed is appending to a buffered flow: [AppEventBus.tryEmit] and
     * [BackgroundFileWatcher.unwatchAsync] enqueue and return, delivering nothing inline, so they
     * never block the holder or re-enter this class. Eviction relies on that — it happens under the
     * lock and has to hand work to the watcher.
     * Starting a coroutine is allowed too, as it only dispatches: [getOrStartLoadingJob],
     * [backgroundForDraw] and [decodeBackground] start one under the lock.
     */
    private val lock = Any()

    // Insertion-ordered for stable iteration/logging; LRU is driven by [PageCacheEntry.lastAccessSeq].
    private val entries = LinkedHashMap<String, PageCacheEntry>()

    // Pages held with [hold]: never evicted, keep their background when the pool is trimmed, and
    // repainted when their background file changes. Kept apart from [entries] so a page held before
    // it loads is held from the start.
    private val held = HashSet<String>()

    // Running total; invariant (enforced by construction + [assertTotalsLocked]):
    //   entriesTotalBytes == entries.values.sumOf { it.sizeBytes }
    private var entriesTotalBytes = 0L
    private var accessSeq = 0L

    // Shared background pool, keyed by file and PDF page. Large bitmaps are managed on
    // their OWN budget line ([trimBackgroundsLocked]), separate from stroke/image page eviction, so
    // a page full of cheap strokes is never evicted just because backgrounds are big.
    private val backgroundCache = LinkedHashMap<BackgroundPage, CachedBackground>()
    private val backgroundDecodes = HashMap<BackgroundDecode, Deferred<CachedBackground?>>()
    private val backgroundVersions = HashMap<String, BackgroundVersion>()
    private val initialBackgroundVersion = BackgroundVersion(0)
    private var bgAccessSeq = 0L

    private var backgroundRevision = 0L

    // Edits not in the database yet, per page: [unsaved] collects new ones, [saving] holds the ones
    // [PageSaver] is writing. Kept apart from [entries] so evicting a page never drops its edits; a
    // page loaded again gets them laid over its rows (see [mergeLoadedLocked]). Guarded by [lock].
    private val unsaved = HashMap<String, PageChanges>()
    private val saving = HashMap<String, PageChanges>()

    // Wakes [PageSaver] when [unsaved] gains changes. Conflated: one pending signal is enough.
    private val unsavedSignal = Channel<Unit>(Channel.CONFLATED)
    internal val unsavedChanges: ReceiveChannel<Unit> get() = unsavedSignal

    // Fraction of the ART app-heap that stroke pages + backgrounds may use together. The rest is
    // left uncounted for the windowed bitmap, Compose/UI objects, and a load's transient stroke
    // copy. Tune down first if the app OOMs.
    private val heapBudgetFraction = 0.7

    // Stroke/image page budget. Governs entry eviction only — backgrounds aren't counted against it,
    // so a pathologically large page may use the whole ceiling, evicting backgrounds first.
    @VisibleForTesting
    internal var budget = CacheBudget(
        { Runtime.getRuntime().maxMemory() }, fraction = heapBudgetFraction, reserveBytes = 0L
    )

    // ARGB_8888; backgrounds and windowed bitmaps are both 4 bytes per pixel.
    private val bytesPerPixel = 4

    // Ceiling on the background floor below, as a fraction of the ART heap ceiling, so one
    // pathologically large background cannot justify keeping the whole pool resident.
    private val maxBackgroundFloorFraction = 0.25

    // Background files are watched by [BackgroundFileWatcher], which has its own lock. It is called
    // only OUTSIDE [lock] (it touches the filesystem) and never calls back in; it reports changed
    // files through a flow, collected in [init], and the pages showing them are found here.

    val dataLoadingScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        collectBackgroundFileChanges()
    }

    /* ---------------- entry helpers (must hold [lock]) ---------------- */

    private fun getOrCreateEntryLocked(pageId: String): PageCacheEntry =
        entries.getOrPut(pageId) { PageCacheEntry(pageId) }

    private fun touchLocked(entry: PageCacheEntry) {
        entry.lastAccessSeq = ++accessSeq
    }

    /** A page is pinned (never evicted) while it is held or has an active load. */
    private fun isPinnedLocked(pageId: String, entry: PageCacheEntry): Boolean =
        pageId in held || entry.loadJob?.isActive == true

    /** Distinct background bitmaps, counted once (dedup pool) — the background budget line. */
    private fun backgroundBytesLocked(): Long =
        backgroundCache.values.sumOf { it.bitmapBytes() }

    /** Total resident bytes for reporting only (stroke/image entries + pooled backgrounds). */
    private fun residentBytesLocked(): Long = entriesTotalBytes + backgroundBytesLocked()

    /**
     * Bytes for one screen-sized ARGB_8888 bitmap. Read fresh rather than captured in a field:
     * [SCREEN_WIDTH]/[SCREEN_HEIGHT] are globals that MainActivity overwrites with real display
     * metrics, which can happen after this singleton is constructed — a captured value could be the
     * pre-init EpdController guess.
     */
    private fun screenBitmapBytes(): Long =
        SCREEN_WIDTH.toLong() * SCREEN_HEIGHT * bytesPerPixel

    /**
     * Floor for [backgroundCapLocked]: room for a shown page's background plus one neighbour's,
     * so an ordinary page turn doesn't re-decode a PDF page.
     *
     * Measured from the backgrounds actually resident rather than assumed from the screen. A
     * background is rendered at screen width and the source PDF's own aspect ratio, so it is
     * routinely taller than the screen — on a 2560-wide panel a single page measured ~42 MB against
     * a 17.6 MB screen bitmap. A fixed floor can be smaller than one background: the cap would pin
     * to it, every non-current background would be evicted on sight, and each page turn would pay a
     * fresh render. Bounded by [maxBackgroundFloorFraction]. Must hold [lock].
     */
    private fun minBackgroundBytesLocked(): Long {
        val largestResident = backgroundCache.values.maxOfOrNull { it.bitmapBytes() } ?: 0L
        val floor = maxOf(largestResident, screenBitmapBytes()) * 2
        val bound = (Runtime.getRuntime().maxMemory() * maxBackgroundFloorFraction).toLong()
        return floor.coerceAtMost(bound)
    }

    /**
     * Byte budget for the background pool: heap left under the ceiling after resident stroke/image
     * bytes, floored at [minBackgroundBytesLocked]. Strokes (resident + [pendingEntryBytes] of a
     * page about to load) are weighted ×2 so a growing stroke page yields background heap ahead of
     * its own load's transient copy.
     */
    private fun backgroundCapLocked(pendingEntryBytes: Long = 0L): Long {
        val ceiling = (Runtime.getRuntime().maxMemory() * heapBudgetFraction).toLong()
        return (ceiling - 2 * entriesTotalBytes - 2 * pendingEntryBytes)
            .coerceAtLeast(minBackgroundBytesLocked())
    }

    /**
     * Evict least-recently-used pooled backgrounds until the pool fits [backgroundCapLocked].
     * Backgrounds of held pages are never evicted. An evicted background leaves its page's
     * [PageCacheEntry.backgroundRequest] intact and is transparently reloaded on demand by
     * [ensureBackgroundLoaded] when that page is next shown — so this is safe for still-resident
     * pages. Must hold [lock].
     */
    private fun trimBackgroundsLocked(pendingEntryBytes: Long = 0L) {
        val cap = backgroundCapLocked(pendingEntryBytes)
        var total = backgroundBytesLocked()
        if (total <= cap) return
        val heldKeys = held.mapNotNullTo(HashSet()) { entries[it]?.backgroundSource }
        val victims = backgroundCache.values
            .asSequence()
            .filter { it.frame.source !in heldKeys }
            .sortedBy { it.lastAccessSeq }
            .toList()
        var evicted = 0
        for (bg in victims) {
            if (total <= cap) break
            backgroundCache.remove(bg.frame.source)
            total -= bg.bitmapBytes()
            evicted++
        }
        if (evicted > 0)
            log.d("trimBackgrounds evicted $evicted background(s) (cap=${cap / 1024 / 1024}MB, now=${total / 1024 / 1024}MB)")
    }

    /**
     * Ensures [pageId]'s background bitmap is resident, reloading it if the pool evicted it while the
     * page's strokes stayed cached. No-op if already present (just bumps its LRU stamp).
     */
    private suspend fun ensureBackgroundLoaded(pageId: String) {
        if (pageId.isEmpty()) return
        val entry = synchronized(lock) { entries[pageId] } ?: return
        val request = synchronized(lock) {
            if (entry.backgroundIsNative == true) return
            entry.backgroundRequest
        }
        if (request == null) preLoadBackground(pageId) else loadBackground(entry, request)
    }

    /**
     * Recompute an entry's stroke/image resident size and apply the delta to [entriesTotalBytes].
     * O(#strokes), same order as the list copies already done on edit.
     */
    private fun recomputeEntrySizeLocked(entry: PageCacheEntry) {
        val strokeList = entry.strokes
        val imageList = entry.images
        val strokeCount = strokeList?.size ?: 0
        val pointCount = strokeList?.sumOf { it.points.size.toLong() } ?: 0L
        val imageCount = imageList?.size ?: 0
        val newSize = PageMemoryModel.entryBytes(strokeCount, pointCount, imageCount)
        entriesTotalBytes += newSize - entry.sizeBytes
        entry.sizeBytes = newSize
        entry.sizeComputed = true
        assertTotalsLocked()
    }

    private fun assertTotalsLocked() {
        if (!BuildConfig.DEBUG) return
        val sum = entries.values.sumOf { it.sizeBytes }
        if (sum != entriesTotalBytes)
            log.e("Cache size accounting drift: total=$entriesTotalBytes but sum(entries)=$sum")
    }

    private fun evictCandidatesLocked(): List<EvictCandidate> =
        entries.map { (id, e) -> EvictCandidate(id, e.sizeBytes, isPinnedLocked(id, e), e.lastAccessSeq) }

    /* ---------------- memory reporting ---------------- */

    /**
     * A consistent snapshot of the cache's memory accounting, for the debug memory view. Taken under
     * [lock] so the budget lines and the per-page rows always agree with each other; everything is
     * copied into immutable value types so the caller holds no live cache references.
     *
     * O(#resident strokes) — [PageMemoryRow.pointCount] sums each stroke's point list, which is the
     * figure [PageMemoryModel] is calibrated against. That is enough work, under a lock the drawing
     * path also takes, that callers must sample off the main thread.
     */
    fun memorySnapshot(): MemorySnapshot = synchronized(lock) {
        val runtime = Runtime.getRuntime()
        val pages = entries.map { (id, e) ->
            PageMemoryRow(
                pageId = id,
                strokeCount = e.strokes?.size ?: 0,
                pointCount = e.strokes?.sumOf { it.points.size.toLong() } ?: 0L,
                imageCount = e.images?.size ?: 0,
                sizeBytes = e.sizeBytes,
                estimateBytes = e.estimateBytes,
                bitmapBytes = e.bitmap?.get()?.allocationByteCount?.toLong() ?: 0L,
                backgroundKey = e.backgroundSource?.debugId,
                loaded = e.loaded,
                loading = e.loadJob?.isActive == true,
                pinned = isPinnedLocked(id, e),
                held = id in held,
                lastAccessSeq = e.lastAccessSeq,
            )
        }.sortedByDescending { it.sizeBytes }

        val backgrounds = backgroundCache.values.map { bg ->
            BackgroundMemoryRow(
                id = checkNotNull(bg.frame.source).debugId,
                name = File(bg.path).name,
                pageNumber = bg.pageNumber,
                renderWidth = bg.renderWidth,
                bytes = bg.bitmapBytes(),
                resident = bg.bitmap != null,
                lastAccessSeq = bg.lastAccessSeq,
            )
        }.sortedByDescending { it.bytes }

        MemorySnapshot(
            maxHeapBytes = runtime.maxMemory(),
            totalHeapBytes = runtime.totalMemory(),
            freeHeapBytes = runtime.freeMemory(),
            nativeHeapBytes = Debug.getNativeHeapAllocatedSize(),
            heapBudgetFraction = heapBudgetFraction,
            entryCapBytes = budget.capBytes(),
            entryBytes = entriesTotalBytes,
            backgroundCapBytes = backgroundCapLocked(),
            backgroundBytes = backgroundBytesLocked(),
            heldPageIds = held.toList(),
            pages = pages,
            backgrounds = backgrounds,
        )
    }

    /* ---------------- loading ---------------- */

    /**
     * Returns the existing loading Job for the page, or starts and returns a new one. Locking is
     * handled internally; suspend work (the cost estimate) runs outside the lock.
     *
     * [isPrefetch] pages are admitted only into spare budget and never evict. A shown page
     * ([isPrefetch] = false) is never refused: it evicts unpinned pages to fit, and loads anyway
     * (emitting an over-budget telemetry event) if it still doesn't fit.
     */
    private suspend fun getOrStartLoadingJob(
        pageId: String,
        isPrefetch: Boolean,
        shownArea: Rect? = null,
        zoom: Float = 1f,
    ): Job? {
        if (pageId.isEmpty()) {
            log.e("Page id is empty")
            logCallStack("PageRepository.getById")
            return null
        }

        // Fast path: an active or already-loaded job needs no DB work.
        synchronized(lock) {
            val e = entries[pageId]
            val job = e?.loadJob
            if (job?.isActive == true) return job
            if (job?.isCompleted == true && e.loaded) return job
        }

        // Estimate the page's resident cost from its compressed blob size (suspend DB) — no lock.
        // null means the estimate failed: a shown page then fails open (loads anyway) while a
        // prefetch fails closed (is skipped) — see [decideAdmission].
        val estimate: Long? = try {
            estimatePageCostBytes(pageId, shownArea, zoom)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w("Cost estimate failed for $pageId: ${e.message}")
            null
        }

        var result: Job? = null
        // Recorded under the lock, reported after it: an admission report is telemetry, and
        // tryEmit + remote logging have no business running with the drawing lock held.
        var overBudgetCap: Long? = null
        synchronized(lock) {
            val existing = entries[pageId]?.loadJob
            val loaded = entries[pageId]?.loaded == true
            when {
                existing?.isActive == true -> result = existing
                existing?.isCompleted == true && loaded -> result = existing
                else -> {
                    val cap = budget.capBytes()
                    // Subtract what this page already holds so a partially-resident page (strokes
                    // drawn during load / partial re-load) isn't double-counted.
                    val alreadyResident = entries[pageId]?.sizeBytes ?: 0L
                    val decision = decideAdmission(
                        isPrefetch = isPrefetch,
                        estimateBytes = estimate,
                        alreadyResidentBytes = alreadyResident,
                        // Page eviction is gated on stroke/image bytes only; backgrounds have their
                        // own budget line ([trimBackgroundsLocked]) and never evict a stroke page.
                        residentBytes = entriesTotalBytes,
                        cap = cap,
                        candidates = evictCandidatesLocked(),
                    )
                    when (decision) {
                        AdmissionDecision.Skip -> {
                            log.d("Load of $pageId skipped (prefetch, no spare budget / unknown cost; cap=$cap)")
                        }

                        is AdmissionDecision.Load -> {
                            decision.evict.forEach { removePageLocked(it) }
                            // Shrink the background pool to leave heap for this page's incoming
                            // strokes, so a large current-page load can't OOM against resident
                            // backgrounds. Evicted backgrounds reload on demand.
                            val incoming = ((estimate ?: 0L) - alreadyResident).coerceAtLeast(0L)
                            trimBackgroundsLocked(pendingEntryBytes = incoming)
                            if (decision.overBudget) overBudgetCap = cap
                            val entry = getOrCreateEntryLocked(pageId)
                            entry.estimateBytes = estimate ?: 0L
                            if (shownArea != null) {
                                entry.shownArea = Rect(shownArea)
                                entry.shownZoom = zoom
                            }
                            // Started under the lock on purpose: creating the job and publishing it
                            // to the entry must be atomic, or a concurrent caller sees no active job
                            // and starts a second load. (A lazily-started job would report
                            // isActive=false in that window, which also unpins it from eviction.)
                            // This is a dispatch onto Dispatchers.Default — a queue append, running
                            // no user code inline — so it is safe to hold the lock across.
                            val newJob = dataLoadingScope.launch { loadPageFromDb(this, pageId) }
                            entry.loadJob = newJob
                            touchLocked(entry)
                            result = newJob
                        }
                    }
                }
            }
        }

        overBudgetCap?.let { cap ->
            log.w("Over-budget load $pageId: est=$estimate cap=$cap — loading anyway")
            appEventBus.tryEmit(
                AppEvent.LogMessage(
                    reason = "PageDataManager.admission",
                    message = "Over-budget page load: est=${(estimate ?: 0L) / 1024 / 1024}MB " +
                        "cap=${cap / 1024 / 1024}MB pageId=$pageId"
                )
            )
        }
        return result
    }

    /**
     * Pre-load resident estimate for [pageId]: its strokes not tiled yet and those of the tiles
     * around [shownArea] at [zoom], or all its strokes if it has no tiles.
     */
    private suspend fun estimatePageCostBytes(pageId: String, shownArea: Rect?, zoom: Float = 1f): Long {
        val tileRepository = appRepository.tileRepository
        if (tileRepository.hasTiles(pageId)) {
            val area = shownArea ?: appRepository.pageRepository.getById(pageId)?.let(::openingArea)
            if (area != null) {
                val shownRect = area.toTileRect()
                val tiles = tileRepository.tilesOf(pageId)
                val picked = pickViewTiles(tiles, shownRect, wantedBounds(shownRect, screenShortSide, screenLongSide), zoom)
                return tileRepository.untiledCostBytes(pageId) + tiles
                    .filter { it.id in picked }.sumOf { it.costBytes }
            }
        }
        val stored = appRepository.strokeRepository.measurePageStrokes(pageId)
        return PageMemoryModel.estimateResidentBytes(stored.count, stored.pointBytes)
    }

    /** Ensures that [pageId] is loaded as a shown page; suspends until load is finished. */
    suspend fun requestPageLoadJoin(pageId: String, shownArea: Rect? = null, zoom: Float = 1f) {
        log.d("requestPageLoadJoin($pageId)")
        awaitPageLoad(pageId, shownArea, zoom)
        shownArea?.let { showArea(pageId, it, zoom, immediate = true) }
        // Strokes may be cached from a prior visit while the background pool evicted its bitmap;
        // reload it so a shown page never draws blank.
        ensureBackgroundLoaded(pageId)
    }

    /**
     * Loads [pageId] as a shown page and waits for its strokes and images. Unlike
     * [requestPageLoadJoin], doesn't reload its background, so a caller that only waits for the
     * page doesn't decode the background a second time alongside the view that draws it.
     */
    suspend fun awaitPageLoad(pageId: String, shownArea: Rect? = null, zoom: Float = 1f) {
        getOrStartLoadingJob(pageId, isPrefetch = false, shownArea, zoom)?.join()
    }

    /**
     * Cancels and removes every page still loading, except those in [keep] and held ones: a
     * caller that has not caught up with a page change must not stop the load of a shown page.
     */
    fun cancelLoadsExcept(keep: Set<String>) {
        synchronized(lock) {
            val toCancel = entries
                .filter { (id, e) -> e.loadJob?.isActive == true && id !in keep && id !in held }
                .keys.toList()
            for (id in toCancel) {
                entries[id]?.loadJob?.cancel()
                log.d("Cancelled load for page $id")
                removePageLocked(id)
            }
        }
    }

    /** Loads [pageIds], in order, into spare budget without waiting for them. */
    suspend fun prefetch(pageIds: List<String>) {
        log.d("prefetch($pageIds)")
        try {
            for (pageId in pageIds) {
                val _ = getOrStartLoadingJob(pageId, isPrefetch = true)
                ensurePrefetchedBackground(pageId)
            }
        } catch (e: CancellationException) {
            log.i("Prefetch was cancelled: ${e.message}")
        } catch (e: Exception) {
            log.e("Error prefetching pages", e)
            appEventBus.tryEmit(
                AppEvent.ActionHint("Error encountered while caching neighbors", 5000)
            )
        }
    }

    /**
     * Warms a prefetched page's background only when the page is already resident: in that case its
     * load short-circuits and won't re-run [preLoadBackground], so if the pool evicted its
     * background we reload it here. A not-yet-loaded page loads its background as part of its fresh
     * load, so we skip it here to avoid decoding the same bitmap twice.
     */
    private suspend fun ensurePrefetchedBackground(pageId: String) {
        val alreadyLoaded = synchronized(lock) { entries[pageId]?.loaded == true }
        if (alreadyLoaded) ensureBackgroundLoaded(pageId)
    }

    private suspend fun preLoadBackground(pageId: String) {
        val entry = synchronized(lock) { entries[pageId] } ?: return
        val page = appRepository.pageRepository.getById(pageId) ?: return
        val background = backgroundToLoad(page)
        val follows = appRepository.isObservable(page.notebookId)
        val request = synchronized(lock) {
            if (entries[pageId] !== entry) return
            entry.followsBackgroundFile = follows
            entry.backgroundRequest ?: if (background != null) {
                requestBackgroundLocked(entry, background.path, background.pageNumber, background.width)
            } else {
                entry.backgroundIsNative = true
                return
            }
        }
        loadBackground(entry, request)
    }

    /**
     * The render of [page]'s background that its load makes; null for a native background, which
     * has no file, and for a page of a notebook following a PDF that has no page for it.
     */
    private suspend fun backgroundToLoad(page: Page): BackgroundRender? {
        val type = page.getBackgroundType()
        val notebookPage = if (type == BackgroundType.AutoPdf)
            BackgroundType.AutoPdf.getPage(appRepository, page.notebookId, page.id) else null
        val pageNumber = type.filePage(page.background, notebookPage) ?: return null
        return BackgroundRender(page.background, pageNumber, backgroundRenderWidth(page.sheet, 1f))
    }

    private suspend fun loadPageFromDb(coroutineScope: CoroutineScope, pageId: String) {
        // This coroutine's own Job (identical to the entry's loadJob set in getOrStartLoadingJob).
        val myJob = coroutineScope.coroutineContext[Job]
        val loadStart = SystemClock.elapsedRealtime()
        try {
            log.d("Loading page $pageId")
            preLoadBackground(pageId)

            // Opened before the read: a change saved after it leaves pending before the merge, while
            // the rows read may not have it. Only the load that owns the entry opens it, so a stale
            // load can't replace the log of the current one.
            val readTarget = synchronized(lock) {
                val entry = entries[pageId]
                if (entry == null || entry.loadJob !== myJob) {
                    log.d("Discarding stale/cancelled load of $pageId")
                    return
                }
                entry.savedWhileLoading = PageChanges()
                Triple(entry.shownArea?.let(::Rect), entry.shownZoom, editedStrokeIdsLocked(pageId))
            }

            // Suspend I/O happens OUTSIDE the lock.
            val pageWithData = readPage(pageId, readTarget.first, readTarget.second, readTarget.third)
            if (pageWithData == null) {
                synchronized(lock) {
                    entries[pageId]?.takeIf { it.loadJob === myJob }?.savedWhileLoading = null
                }
                log.w("Missing page Data.")
                appEventBus.tryEmit(AppEvent.ActionHint("Missing Page Data", 2000))
                return
            }

            synchronized(lock) {
                // Commit only if this load still owns the entry. A cancel landing after
                // getWithDataById returned would otherwise let this block re-create a "zombie" entry
                // the cancel path already removed. Cancel+removePageLocked are paired under [lock],
                // so a mismatched (or absent) loadJob means this result is stale — discard it.
                val entry = entries[pageId]
                if (entry == null || entry.loadJob !== myJob) {
                    log.d("Discarding stale/cancelled load result for $pageId")
                    return
                }
                if (entry.strokes != null || entry.images != null)
                    log.d("Joining edits made during page loading with the loaded page")
                // Later ones win: saved during the read, being saved, unsaved.
                val pending = PageChanges().apply {
                    entry.savedWhileLoading?.let { putAll(it) }
                    saving[pageId]?.let { putAll(it) }
                    unsaved[pageId]?.let { putAll(it) }
                }
                val inMemory = entry.strokes.orEmpty().mapTo(HashSet()) { it.id }
                entry.strokes =
                    mergeLoadedLocked(entry.strokes, pageWithData.strokes, pending.strokes, Stroke::id)
                entry.tiles = pageWithData.tiles
                entry.loadedTiles.clear()
                entry.loadedTiles += pageWithData.loadedTiles
                entry.dirtyTiles.clear()
                entry.dirtyTiles += pageWithData.dirtyTiles
                entry.strokeTile.clear()
                pageWithData.strokeTile.forEach { (strokeId, tileId) ->
                    if (strokeId !in pending.strokes && strokeId !in inMemory) entry.strokeTile[strokeId] = tileId
                }
                entry.images =
                    mergeLoadedLocked(entry.images, pageWithData.images, pending.images, Image::id)
                entry.finishContentLoad(pageWithData.page.updatedAt.time)
                recomputeEntrySizeLocked(entry)
                touchLocked(entry)
                logEstimateVsActualLocked(entry)
            }
            synchronized(lock) {
                entries[pageId]?.takeIf { it.tiles != null }?.let { entry ->
                    entry.shownArea?.let { Rect(it) to entry.shownZoom }
                }
            }?.let { (area, zoom) -> showArea(pageId, area, zoom, immediate = true) }
        } catch (e: CancellationException) {
            log.w("Loading of page $pageId was cancelled.")
            dropUnfinishedLoad(pageId, myJob)
            throw e  // rethrow cancellation
        } catch (e: Exception) {
            // Anything else (a Room error, a corrupt stroke blob, an OOM decoding a background)
            // would otherwise leave this scope's SupervisorJob with no handler and kill the process.
            // It would also leave the entry holding a completed-but-empty load job, which only the
            // inconsistency repair in [validatePageDataLoaded] would eventually notice — so drop the
            // half-built entry here and let the next request start a clean load.
            log.e("Loading of page $pageId failed", e)
            appEventBus.tryEmit(AppEvent.ActionHint("Could not load page", 3000))
            dropUnfinishedLoad(pageId, myJob)
        } finally {
            val loaded = synchronized(lock) {
                entries[pageId]?.takeIf { it.loaded }?.let { "${it.strokes?.size} strokes, ${it.sizeBytes / 1024} KiB" }
            }
            log.i("Load of page $pageId took ${SystemClock.elapsedRealtime() - loadStart} ms: ${loaded ?: "not loaded"}")
        }
    }

    private class PageRead(
        val page: Page,
        val strokes: List<Stroke>,
        val images: List<Image>,
        val tiles: List<PlacedTile>?,
        val loadedTiles: Set<String>,
        val strokeTile: Map<String, String>,
        val dirtyTiles: Set<String>,
    )

    /**
     * Reads [pageId]: a tiled page its strokes not tiled yet and those of the tiles around
     * [shownArea] at [zoom] (or its opening area) and of its dirty tiles, any other page all of
     * them. A tile is dirty if strokes left it, or holds one of [editedIds]. Null if the page is
     * missing.
     */
    private suspend fun readPage(pageId: String, shownArea: Rect?, zoom: Float, editedIds: Set<String>): PageRead? {
        val tileRepository = appRepository.tileRepository
        if (tileRepository.hasTiles(pageId)) {
            val read = tileRepository.read {
                val page = pageOf(pageId) ?: return@read null
                val counted = countedTilesOf(pageId)
                val tiles = counted.map { it.tile.toPlacedTile() }
                if (tiles.isEmpty()) return@read null
                val dirty = dirtyTilesOf(counted, editedIds)
                val shown = (shownArea ?: openingArea(page)).toTileRect()
                val wanted = wantedBounds(shown, screenShortSide, screenLongSide)
                val picked = pickViewTiles(tiles, shown, wanted, zoom, dirty).toList()
                val rows = if (picked.size <= MAX_SQL_ARGS) {
                    untiledStrokesAnd(pageId, picked)
                } else {
                    untiledStrokesOf(pageId) + picked.chunked(MAX_SQL_ARGS).flatMap { strokesOf(it) }
                }
                PageRead(
                    page = page,
                    strokes = rows.map { it.stroke.withNormalizedPressure() },
                    images = imagesOf(pageId),
                    tiles = tiles,
                    loadedTiles = picked.toSet(),
                    strokeTile = rows.mapNotNull { row -> row.tileId?.let { row.stroke.id to it } }.toMap(),
                    dirtyTiles = dirty,
                )
            }
            if (read != null) return read
        }
        val data = appRepository.pageRepository.getWithDataById(pageId) ?: return null
        return PageRead(data.page, data.strokes, data.images, null, emptySet(), emptyMap(), emptySet())
    }

    private suspend fun TileDao.dirtyTilesOf(counted: List<CountedTile>, editedIds: Set<String>): Set<String> {
        val dirty = counted.filter { it.dirty }.mapTo(HashSet()) { it.tile.id }
        editedIds.chunked(MAX_SQL_ARGS).forEach { dirty += tilesHolding(it) }
        return dirty
    }

    /** Ids of [pageId]'s strokes edited but not yet saved, or being saved. Must hold [lock]. */
    private fun editedStrokeIdsLocked(pageId: String): Set<String> = HashSet<String>().apply {
        saving[pageId]?.let { addAll(it.strokes.keys) }
        unsaved[pageId]?.let { addAll(it.strokes.keys) }
        entries[pageId]?.tileReads?.forEach { addAll(it.strokes.keys) }
    }

    /** A part of a page, in page pixels, that has more to draw since its tiles or their previews loaded. */
    data class TilesLoaded(val pageId: String, val area: Rect)

    private val tilesLoadedFlow = MutableSharedFlow<TilesLoaded>(extraBufferCapacity = 64)

    /** Parts of pages whose tiles loaded, to be drawn again. */
    val tilesLoaded: SharedFlow<TilesLoaded> = tilesLoadedFlow.asSharedFlow()

    private val pdfClipTiles = PdfClipTiles(
        dataLoadingScope,
        muPdf = { GlobalAppSettings.current.muPdfRendering },
        onReady = { pageId, area -> tilesLoadedFlow.tryEmit(TilesLoaded(pageId, area)) },
    )

    /**
     * Tells which part of [pageId] its view shows at [zoom], in page pixels, so its PDF background,
     * drawn [pageWidth] wide, gets full-quality tiles there once the view settles. [tilesLoaded]
     * tells when they are in. A null [pageId] drops them.
     */
    fun showPdfClips(pageId: String?, zoom: Float, shown: Rect, pageWidth: Int) {
        val source = pageId?.let { synchronized(lock) { pdfClipSourceLocked(it, pageWidth) } }
        pdfClipTiles.show(source, zoom, shown)
    }

    /** Drops the PDF background tiles held for [pageId], if they are its. */
    fun dropPdfClips(pageId: String) = pdfClipTiles.drop(pageId)

    /** Draws [pageId]'s PDF background tiles in [area] (page pixels) on [canvas], scaled to the page and moved by [scroll]. */
    internal fun drawPdfClips(canvas: Canvas, pageId: String, pageWidth: Int, scroll: Offset, area: Rect) {
        val source = synchronized(lock) { pdfClipSourceLocked(pageId, pageWidth) } ?: return
        pdfClipTiles.draw(canvas, source, scroll, area)
    }

    private fun pdfClipSourceLocked(pageId: String, pageWidth: Int): PdfClipSource? {
        val source = entries[pageId]?.backgroundSource ?: return null
        if (!source.path.endsWith(".pdf", ignoreCase = true)) return null
        return PdfClipSource(pageId, source.path, source.pageNumber, pageWidth, versionOfLocked(source.path).number)
    }

    /**
     * Tells which part of [pageId] a view shows at [zoom], in page pixels: tiles far from it (or
     * all non-dirty tiles when zoomed out to overview) drop their strokes, previews are requested
     * right away, and missing stroke tiles load once the view settles (or right away with
     * [immediate]). A page loaded whole, or still loading, only records it.
     */
    fun showArea(pageId: String, shown: Rect, zoom: Float = 1f, immediate: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        val needsWarm = !tilePreviews.isWarmedFor(pageId)
        var warmTiles: List<PlacedTile>? = null
        val plan = synchronized(lock) {
            val entry = entries[pageId] ?: return
            entry.updateShown(shown, zoom, now, immediate)
            val tiles = entry.tiles
            if (!entry.loaded || tiles == null) return
            val shownRect = shown.toTileRect()
            val kept = keptBounds(shownRect, screenShortSide, screenLongSide)
            if (entry.wholePageUsers == 0) dropTilesForViewLocked(entry, shownRect, kept, zoom)
            val lookahead = previewLookaheadBounds(
                shownRect, entry.scrollVelocityX, entry.scrollVelocityY, zoom, screenShortSide, screenLongSide,
            )
            val plan = pickPreviewPlan(entry.previewableTiles(), shownRect, lookahead)
            if (needsWarm) warmTiles = warmPreviewOrder(tiles, entry.dirtyTiles, shownRect)
            entry.tileLoadJob?.cancel()
            entry.tileLoadJob = if (zoom > OVERVIEW_ZOOM) {
                dataLoadingScope.launch {
                    if (!immediate) delay(TILE_LOAD_SETTLE_MS)
                    loadViewTiles(entry)
                }
            } else null
            plan
        }
        warmTiles?.let { tiles ->
            tilePreviews.warmPage(pageId, tiles.mapNotNull { previewTarget(pageId, it) })
        }
        tilePreviews.setViewport(
            pageId = pageId,
            visible = plan.visible.mapNotNull { previewTarget(pageId, it) },
            lookahead = plan.lookahead.mapNotNull { previewTarget(pageId, it) },
        )
    }

    /** A tile's preview to draw where its strokes are not loaded: [bitmap] stretched over [area], in page pixels. */
    class TilePreview(val bitmap: Bitmap, val area: Rect)

    /**
     * The previews to draw in [area] of [pageId], in page pixels: of its tiles whose strokes are not
     * loaded. Those not in memory yet are fetched, and [tilesLoaded] tells when they are.
     */
    fun tilePreviews(pageId: String, area: Rect): List<TilePreview> {
        val tiles = synchronized(lock) {
            entries[pageId]?.previewableTiles()?.filter { it.inkBounds?.intersects(area) == true }
        } ?: return emptyList()
        return tiles.mapNotNull { tile ->
            val bitmap = tilePreviews.cached(tile.id)
            if (!tilePreviews.hasFullPreview(tile.id)) requestPreview(pageId, tile)
            bitmap?.let { TilePreview(it, previewArea(tile.inkBounds ?: return@mapNotNull null)) }
        }
    }

    private fun previewTarget(pageId: String, tile: PlacedTile): TilePreviews.Target? {
        val area = previewArea(tile.inkBounds ?: return null)
        return TilePreviews.Target(tile.id) { emitPreviewReady(pageId, area) }
    }

    private fun emitPreviewReady(pageId: String, area: Rect) {
        val visible = synchronized(lock) {
            val shown = entries[pageId]?.shownArea ?: return
            Rect.intersects(shown, area)
        }
        if (visible) tilesLoadedFlow.tryEmit(TilesLoaded(pageId, area))
    }

    private fun requestPreview(pageId: String, tile: PlacedTile) {
        val area = previewArea(tile.inkBounds ?: return)
        tilePreviews.request(pageId, tile.id) { tilesLoadedFlow.tryEmit(TilesLoaded(pageId, area)) }
    }

    /**
     * Runs [block] with every stroke of [pageId] loaded, none dropped until it returns: for an edit
     * that moves strokes the view doesn't show. Null, without running it, if they can't be loaded.
     */
    suspend fun <T> withWholePage(pageId: String, block: () -> T): T? {
        awaitPageLoad(pageId)
        val entry = synchronized(lock) {
            val entry = entries[pageId] ?: return null
            entry.wholePageUsers++
            entry
        }
        try {
            withContext(Dispatchers.IO) { loadMissingWholePageTiles(entry) }
            if (synchronized(lock) { entries[pageId] !== entry || !entry.complete }) {
                log.w("Page $pageId could not be loaded whole")
                return null
            }
            return block()
        } finally {
            synchronized(lock) { entry.wholePageUsers-- }
        }
    }

    private class TilesRead(
        val tiles: List<PlacedTile>,
        val retiled: Boolean,
        val tileIds: List<String>,
        val rows: List<com.ethran.notable.data.db.TiledStroke>,
        val dirty: Set<String>,
    )

    private suspend fun loadViewTiles(entry: PageCacheEntry) {
        entry.tileReadMutex.withLock {
            val target = synchronized(lock) {
                if (entries[entry.pageId] !== entry || !entry.loaded) return@synchronized null
                val tiles = entry.tiles ?: return@synchronized null
                val shown = entry.shownArea?.toTileRect() ?: return@synchronized null
                val zoom = entry.shownZoom
                val wanted = wantedBounds(shown, screenShortSide, screenLongSide)
                val missing = pickViewTiles(tiles, shown, wanted, zoom, entry.dirtyTiles)
                    .filter { it !in entry.loadedTiles }
                if (missing.isEmpty()) return@synchronized null
                Triple(missing, shown, zoom)
            } ?: return@withLock
            readAndCommitTiles(entry, target.first, shown = target.second, zoom = target.third)
        }
    }

    private suspend fun loadMissingWholePageTiles(entry: PageCacheEntry) {
        entry.tileReadMutex.withLock {
            val missing = synchronized(lock) {
                if (entries[entry.pageId] !== entry) return@synchronized emptyList()
                entry.tiles.orEmpty().filter { it.inkBounds != null && it.id !in entry.loadedTiles }.map { it.id }
            }
            if (missing.isEmpty()) return@withLock
            readAndCommitTiles(entry, missing, shown = null, zoom = 1f)
        }
    }

    /**
     * Reads [tileIds] of [entry] and commits them under [entry.tileReadMutex]. If the page was
     * tiled again since its tiles were read, loads the new tiles for [shown] (all when null)
     * instead. View loads ([shown] != null) discard tiles that scrolled out of the kept area while
     * the read was in flight.
     */
    private suspend fun readAndCommitTiles(
        entry: PageCacheEntry,
        tileIds: List<String>,
        shown: TileRect?,
        zoom: Float,
    ) {
        val pageId = entry.pageId
        val savedMeanwhile = PageChanges()
        val (known, edited) = synchronized(lock) {
            if (entries[pageId] !== entry) return
            entry.tileReads += savedMeanwhile
            entry.tiles?.mapTo(HashSet()) { it.id } to editedStrokeIdsLocked(pageId)
        }
        try {
            val read = readTilesFromDb(pageId, known, edited, tileIds, shown, zoom)
            val area = synchronized(lock) {
                commitTilesLocked(entry, read, savedMeanwhile, forView = shown != null)
            }
            area?.let {
                tilesLoadedFlow.tryEmit(
                    TilesLoaded(pageId, Rect(it.left.toInt() - 1, it.top.toInt() - 1, it.right.toInt() + 1, it.bottom.toInt() + 1))
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e("Loading tiles of page $pageId failed", e)
        } finally {
            synchronized(lock) {
                entry.tileReads.removeAll { it === savedMeanwhile }
            }
        }
    }

    private suspend fun readTilesFromDb(
        pageId: String,
        known: Set<String>?,
        edited: Set<String>,
        requestedIds: List<String>,
        shown: TileRect?,
        zoom: Float,
    ): TilesRead = appRepository.tileRepository.read {
        val counted = countedTilesOf(pageId)
        val current = counted.map { it.tile.toPlacedTile() }
        val retiled = known != current.mapTo(HashSet()) { it.id }
        val dirty = if (retiled) dirtyTilesOf(counted, edited) else emptySet()
        val tileIds = when {
            !retiled -> requestedIds
            shown == null -> current.filter { it.inkBounds != null }.map { it.id }
            else -> pickViewTiles(current, shown, wantedBounds(shown, screenShortSide, screenLongSide), zoom, dirty).toList()
        }
        TilesRead(current, retiled, tileIds, tileIds.chunked(MAX_SQL_ARGS).flatMap { strokesOf(it) }, dirty)
    }

    /** Commits [read] into [entry], skipping tiles that left the view meanwhile. Must hold [lock]. */
    private fun commitTilesLocked(
        entry: PageCacheEntry,
        read: TilesRead,
        savedMeanwhile: PageChanges,
        forView: Boolean,
    ): InkBounds? {
        val pageId = entry.pageId
        if (entries[pageId] !== entry) return null
        val pending = PageChanges().apply {
            putAll(savedMeanwhile)
            saving[pageId]?.let { putAll(it) }
            unsaved[pageId]?.let { putAll(it) }
        }
        val dirtyAfter = if (read.retiled) read.dirty else entry.dirtyTiles
        val accepted = acceptedTilesLocked(entry, read, dirtyAfter, forView)
        var strokes = entry.strokes.orEmpty()
        if (read.retiled) {
            val reloaded = read.rows.filter { it.tileId in accepted }.mapTo(HashSet()) { it.stroke.id }
            val stale = entry.strokeTile.keys.filterTo(HashSet()) { it !in reloaded }
            strokes = strokes.filter { it.id !in stale }
            entry.strokeTile.keys.removeAll(stale)
            entry.loadedTiles.clear()
            entry.dirtyTiles.clear()
            entry.dirtyTiles += read.dirty
            entry.tiles = read.tiles
        }
        entry.strokes = mergeTileRowsLocked(entry, strokes, read.rows, pending, accepted)
        entry.loadedTiles += accepted
        recomputeEntrySizeLocked(entry)
        touchLocked(entry)
        trimToBudgetLocked(protectPageId = pageId)
        return read.tiles.filter { it.id in accepted }.mapNotNull { it.inkBounds }.reduceOrNull { a, b ->
            InkBounds(minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom))
        }
    }

    /** Subset of [read]'s tiles still wanted by [entry]'s current viewport. Must hold [lock]. */
    private fun acceptedTilesLocked(
        entry: PageCacheEntry,
        read: TilesRead,
        dirty: Set<String>,
        forView: Boolean,
    ): Set<String> {
        val loaded = read.tileIds.toHashSet()
        if (!forView || entry.wholePageUsers > 0) return loaded
        val currentShown = entry.shownArea?.toTileRect() ?: return loaded
        val kept = keptBounds(currentShown, screenShortSide, screenLongSide)
        val discarded = tilesToDrop(read.tiles, loaded, dirty, currentShown, kept, entry.shownZoom)
        return loaded - discarded
    }

    /** Appends newly read strokes belonging to [accepted] tiles, skipping pending edits. Must hold [lock]. */
    private fun mergeTileRowsLocked(
        entry: PageCacheEntry,
        strokes: List<Stroke>,
        rows: List<com.ethran.notable.data.db.TiledStroke>,
        pending: PageChanges,
        accepted: Set<String>,
    ): List<Stroke> {
        val inMemory = strokes.mapTo(HashSet()) { it.id }
        val added = ArrayList<Stroke>()
        for (row in rows) {
            val tileId = row.tileId ?: continue
            if (tileId !in accepted) continue
            val strokeId = row.stroke.id
            if (strokeId in pending.strokes) continue
            if (strokeId in inMemory) {
                if (strokeId in entry.strokeTile) entry.strokeTile[strokeId] = tileId
                continue
            }
            added += row.stroke.withNormalizedPressure()
            entry.strokeTile[strokeId] = tileId
        }
        return strokes + added
    }

    /** Drops the strokes of [entry]'s loaded tiles that [tilesToDrop] selects. Must hold [lock]. */
    private fun dropTilesForViewLocked(entry: PageCacheEntry, shown: TileRect, kept: TileRect, zoom: Float) {
        val tiles = entry.tiles ?: return
        val far = tilesToDrop(tiles, entry.loadedTiles, entry.dirtyTiles, shown, kept, zoom)
        if (far.isEmpty()) return
        val dropped = entry.strokeTile.filterValues { it in far }.keys.toHashSet()
        entry.strokes = entry.strokes?.filter { it.id !in dropped }
        entry.strokeTile.keys.removeAll(dropped)
        entry.loadedTiles.removeAll(far)
        recomputeEntrySizeLocked(entry)
        log.d("Dropped ${far.size} tile(s), ${dropped.size} strokes, of page ${entry.pageId}")
    }

    /**
     * Removes [pageId]'s entry after its load [job] failed or was cancelled, so the next request
     * starts a clean load. A held page can't be removed and keeps its unfinished entry. Leaves it
     * alone once a newer load owns it: a cancelled read of the database still runs to its end, and
     * may finish after the page was requested again.
     */
    private fun dropUnfinishedLoad(pageId: String, job: Job?) = synchronized(lock) {
        val entry = entries[pageId]
        if (entry != null && entry.loadJob === job && !entry.loaded && pageId !in held)
            removePageLocked(pageId)
    }

    /**
     * The page as loaded: its database [rows] with the edits the database doesn't have yet laid
     * over them. Those are [current], the edits made while the page was loading, and [pending], the
     * page's edits by id that are unsaved or were saved while its rows were read, which also include
     * edits made before the page was last evicted. Each id appears once, in its latest version, and
     * removed ones are left out. Must hold [lock].
     */
    private fun <T> mergeLoadedLocked(
        current: List<T>?, rows: List<T>, pending: Map<String, T?>, id: (T) -> String,
    ): List<T> {
        val currentList = current.orEmpty()
        val currentIds = currentList.mapTo(HashSet(), id)
        val merged = ArrayList<T>(rows.size + currentList.size)
        rows.filterTo(merged) { id(it) !in pending && id(it) !in currentIds }
        merged.addAll(currentList)
        pending.values.forEach { if (it != null && id(it) !in currentIds) merged.add(it) }
        return merged
    }

    /** Emits the estimate/actual ratio used to calibrate [PageMemoryModel.BLOB_EXPANSION_K]. */
    private fun logEstimateVsActualLocked(entry: PageCacheEntry) {
        val est = entry.estimateBytes
        if (est > 0) {
            val ratio = entry.sizeBytes.toDouble() / est
            log.i(
                "Cache estimate/actual ${entry.pageId}: est=${est / 1024}KB " +
                    "actual=${entry.sizeBytes / 1024}KB ratio=${"%.2f".format(ratio)} " +
                    "(ratio>1 ⇒ K too small)"
            )
        }
    }

    /** What [checkLoadStateLocked] found; [Inconsistent] is the only case needing repair. */
    private sealed interface LoadState {
        data object Loading : LoadState
        data class Settled(val loaded: Boolean) : LoadState
        data class Inconsistent(val dataLoaded: Boolean, val jobDone: Boolean, val job: Job) :
            LoadState
    }

    /**
     * Pure classification of a page's load state. No emitting, no launching, no repair — so the hot
     * query paths ([getStrokesInRectangle], [getImagesInRectangle]) can ask "is this page usable?"
     * without the answer having side effects. Must hold [lock].
     */
    private fun checkLoadStateLocked(pageId: String): LoadState {
        val entry = entries[pageId]
        val job = entry?.loadJob
        if (job?.isActive == true) return LoadState.Loading
        val jobDone = job?.isCompleted ?: false
        val dataLoaded = entry?.loaded == true
        return if (job != null && dataLoaded != jobDone) {
            LoadState.Inconsistent(dataLoaded, jobDone, job)
        } else {
            LoadState.Settled(dataLoaded)
        }
    }

    /** Whether [pageId]'s data can be read right now. Pure. Must hold [lock]. */
    private fun isUsableLocked(pageId: String): Boolean =
        (checkLoadStateLocked(pageId) as? LoadState.Settled)?.loaded == true

    /**
     * - Verifies loaded data presence and job consistency.
     * - If inconsistent (a completed/cancelled job but partial data, or vice versa), reports it,
     *   schedules a clear+reload, and returns false.
     *
     * The classification happens under [lock]; the report and the repair are issued after it is
     * released, so this never emits an event or starts a coroutine with the lock held.
     */
    fun validatePageDataLoaded(pageId: String): Boolean {
        val state = synchronized(lock) { checkLoadStateLocked(pageId) }
        return when (state) {
            is LoadState.Loading -> {
                log.d("isPageLoaded: Still loading page($pageId).")
                false
            }

            is LoadState.Settled -> state.loaded

            is LoadState.Inconsistent -> {
                appEventBus.tryEmit(
                    AppEvent.LogMessage(
                        reason = "PageDataManager.validatePageDataLoaded",
                        message = "Inconsistent state for page($pageId): dataLoaded=${state.dataLoaded}, " +
                            "jobDone=${state.jobDone}, job=${state.job}, trying to fix."
                    )
                )
                dataLoadingScope.launch {
                    synchronized(lock) {
                        // A held page keeps its entry; its next request loads it again.
                        if (pageId !in held) {
                            entries[pageId]?.loadJob?.cancel()
                            removePageLocked(pageId)
                        } else {
                            log.w("Page($pageId) is held, keeping its entry until it is requested again")
                        }
                    }
                }
                false
            }
        }
    }

    /**
     * Holds [pageId] until [release]: it is never evicted, keeps its background, and is repainted
     * when its background file changes. Doesn't load the page.
     */
    fun hold(pageId: String) {
        synchronized(lock) {
            held += pageId
            entries[pageId]?.let { touchLocked(it) }
        }
    }

    fun release(pageId: String) {
        synchronized(lock) { held -= pageId }
    }

    // A page's screen bitmap sits on a shelf here while no one uses it. A view takes it to draw
    // into, and puts it back when done.

    /**
     * A screen bitmap taken off the shelf, showing [viewport]. It goes back with [putBack], or, once
     * a view shows it, with [onExit].
     */
    internal data class BorrowedBitmap(
        val bitmap: Bitmap,
        val viewport: PageViewport,
        val background: BackgroundFrame,
    )

    /**
     * Takes [pageId]'s bitmap off the shelf to draw into, if it shows [viewport]; the caller owns it
     * from then on. Null if there is none. [style] and [background], if given, are what the page
     * shows now ([OpenPage.backgroundStyle], [OpenPage.backgroundSource]). A bitmap drawn over
     * another file page (a notebook reordered moves an automatic PDF page to another page of the
     * file) is not given, and left.
     */
    internal fun takeBitmapToShow(
        pageId: String,
        viewport: PageViewport,
        style: String? = null,
        background: BackgroundPage? = null,
    ): BorrowedBitmap? =
        synchronized(lock) {
            val entry = entries[pageId] ?: return null
            val shown = entry.bitmapViewport?.takeIf { it.matches(viewport) } ?: return null
            if (background != null && entry.bitmapBackground?.source != background) return null
            val bitmap = entry.bitmap?.get()?.takeIf { !it.isRecycled && it.isMutable }
            val background = entry.bitmapBackground?.takeIf { isCurrentFrameLocked(entry, it, style) }
            clearBitmapLocked(entry)
            if (bitmap != null && background != null) BorrowedBitmap(bitmap, shown, background) else null
        }

    /** [pageId]'s bitmap on the shelf, with the viewport it shows, left there. For tests. */
    fun peekCachedBitmap(pageId: String): Pair<Bitmap, PageViewport>? = synchronized(lock) {
        val entry = entries[pageId] ?: return null
        val bitmap = entry.bitmap?.get() ?: return null
        bitmap to (entry.bitmapViewport ?: return null)
    }

    /**
     * Puts [borrowed] back on [pageId]'s shelf, unless a newer bitmap has been put there meanwhile,
     * the page was dropped, or a background file changed since it was taken (then it may show the
     * old file, and the page draws a new bitmap when next shown).
     */
    internal fun putBack(pageId: String, borrowed: BorrowedBitmap): Unit = synchronized(lock) {
        val entry = entries[pageId] ?: return
        if (entry.bitmap?.get() == null && isCurrentFrameLocked(entry, borrowed.background))
            shelveBitmapLocked(entry, borrowed.bitmap, borrowed.viewport, borrowed.background)
    }

    private fun shelveBitmapLocked(
        entry: PageCacheEntry,
        bitmap: Bitmap,
        viewport: PageViewport,
        background: BackgroundFrame,
    ) {
        entry.bitmap = SoftReference(bitmap)
        entry.bitmapViewport = viewport
        entry.bitmapBackground = background
    }

    /** The background the next full canvas draw can use, including a previous version while loading. */
    internal fun cachedBackgroundFrame(pageId: String): BackgroundFrame? = synchronized(lock) {
        cachedBackgroundFrameLocked(pageId)
    }

    /** A full draw can go on the shelf once the page's content and background are both ready. */
    internal fun frameForFullDraw(pageId: String, style: String, hasFile: Boolean): BackgroundFrame? = synchronized(lock) {
        if (!isUsableLocked(pageId)) return null
        val frame = if (hasFile) cachedBackgroundFrameLocked(pageId) else BackgroundFrame.NATIVE
        frame?.copy(style = style)
    }

    private fun cachedBackgroundFrameLocked(pageId: String): BackgroundFrame? {
        val entry = entries[pageId] ?: return null
        if (entry.backgroundRequest == null) return BackgroundFrame.NATIVE
        return entry.backgroundSource?.let(backgroundCache::get)?.takeIf { it.bitmap != null }?.frame
    }

    internal fun isCurrentFrame(pageId: String, frame: BackgroundFrame, style: String?): Boolean = synchronized(lock) {
        entries[pageId]?.let { isCurrentFrameLocked(it, frame, style) } == true
    }

    private fun isCurrentFrameLocked(entry: PageCacheEntry, frame: BackgroundFrame, style: String? = null): Boolean {
        if (style != null && frame.style != style) return false
        val source = frame.source ?: return entry.backgroundRequest == null
        return source == entry.backgroundSource && versionOfLocked(source.path).number == frame.revision
    }

    private fun clearBitmapLocked(entry: PageCacheEntry) {
        entry.bitmap = null
        entry.bitmapViewport = null
        entry.bitmapBackground = null
    }

    /** Height [pageId]'s strokes and images need, with padding below; at least one screen. */
    fun contentHeight(pageId: String): Int = synchronized(lock) {
        val entry = entries[pageId] ?: return SCREEN_HEIGHT
        val strokesBottom = entry.strokes?.maxOfOrNull { it.bottom.toInt() } ?: 0
        val imagesBottom = entry.images?.maxOfOrNull { it.y + it.height } ?: 0
        val tilesBottom = entry.tiles?.maxOfOrNull { it.inkBounds?.bottom?.toInt() ?: 0 } ?: 0
        max(maxOf(strokesBottom, imagesBottom, tilesBottom) + 50, SCREEN_HEIGHT)
    }

    /**
     * Strokes currently resident for [pageId]. On a tiled page this excludes unloaded tiles;
     * callers that need every stroke must run inside [withWholePage].
     */
    fun getStrokes(pageId: String): List<Stroke> = synchronized(lock) {
        entries[pageId]?.strokes ?: emptyList()
    }

    fun getImages(pageId: String): List<Image> = synchronized(lock) {
        entries[pageId]?.images ?: emptyList()
    }

    /**
     * [page]'s strokes and images from memory, if they match its updatedAt and have no unsaved
     * edits; null otherwise. Spares a thumbnail the database read.
     */
    internal fun savedContent(page: Page): PageWithData? = synchronized(lock) {
        val entry = entries[page.id] ?: return null
        if (!entry.loaded || !entry.complete || entry.cachedContentUpdatedAt != page.updatedAt.time) return null
        if (unsaved[page.id]?.hasEdits == true || saving[page.id]?.hasEdits == true) return null
        PageWithData(page, entry.strokes ?: return null, entry.images ?: return null)
    }

    /* ---------------- edits and saving ---------------- */

    // Each edit changes the cached page and records the change for [PageSaver] in one critical
    // section, so the database ends up with exactly what the cache shows.

    /** Adds [strokes] to [pageId], replacing those it has with the same ids. */
    fun addStrokes(pageId: String, strokes: List<Stroke>) = editPage(pageId) { entry, changes ->
        entry.untile(strokes.map { it.id })
        entry.strokes = withAdded(entry.strokes, strokes, Stroke::id, changes.strokes)
    }

    /** Replaces [pageId]'s strokes that share an id with [strokes]; others in [strokes] are ignored. */
    fun updateStrokes(pageId: String, strokes: List<Stroke>) = editPage(pageId) { entry, changes ->
        entry.untile(strokes.map { it.id })
        entry.strokes = entry.strokes?.let { withUpdated(it, strokes, Stroke::id, changes.strokes) }
    }

    fun removeStrokes(pageId: String, strokeIds: List<String>) = editPage(pageId) { entry, changes ->
        entry.untile(strokeIds)
        entry.strokes = withRemoved(entry.strokes, strokeIds, Stroke::id, changes.strokes)
    }

    /** Removes [removedIds] from [pageId] and adds [added] as one edit, saved together or not at all. */
    fun replaceStrokes(pageId: String, removedIds: List<String>, added: List<Stroke>) =
        editPage(pageId) { entry, changes ->
            entry.untile(removedIds + added.map { it.id })
            val remaining = withRemoved(entry.strokes, removedIds, Stroke::id, changes.strokes)
            entry.strokes = withAdded(remaining, added, Stroke::id, changes.strokes)
        }

    /** Adds [images] to [pageId], replacing those it has with the same ids. */
    fun addImages(pageId: String, images: List<Image>) = editPage(pageId) { entry, changes ->
        entry.images = withAdded(entry.images, images, Image::id, changes.images)
    }

    /** Replaces [pageId]'s images that share an id with [images]; others in [images] are ignored. */
    fun updateImages(pageId: String, images: List<Image>) = editPage(pageId) { entry, changes ->
        entry.images = entry.images?.let { withUpdated(it, images, Image::id, changes.images) }
    }

    fun removeImages(pageId: String, imageIds: List<String>) = editPage(pageId) { entry, changes ->
        entry.images = withRemoved(entry.images, imageIds, Image::id, changes.images)
    }

    /** Records [position] as [pageId]'s position (the page point at the view's top-left), to be saved. */
    fun recordPosition(pageId: String, position: IntOffset) {
        if (pageId.isEmpty()) return
        synchronized(lock) { unsavedLocked(pageId).position = position }
        unsavedSignal.trySend(Unit)
    }

    /** Applies [edit] to [pageId]'s cache entry and its unsaved changes, then wakes [PageSaver]. */
    private inline fun editPage(pageId: String, edit: (PageCacheEntry, PageChanges) -> Unit) {
        synchronized(lock) {
            val entry = getOrCreateEntryLocked(pageId)
            val changes = unsavedLocked(pageId)
            edit(entry, changes)
            changes.editedAtMs = System.currentTimeMillis()
            recomputeEntrySizeLocked(entry)
        }
        unsavedSignal.trySend(Unit)
    }

    private fun unsavedLocked(pageId: String): PageChanges =
        unsaved.getOrPut(pageId) { PageChanges() }

    private fun <T> withAdded(
        current: List<T>?, added: List<T>, id: (T) -> String, changes: MutableMap<String, T?>,
    ): List<T> {
        val ids = added.mapTo(HashSet(), id)
        added.forEach { changes[id(it)] = it }
        return current.orEmpty().filter { id(it) !in ids } + added
    }

    private fun <T> withUpdated(
        current: List<T>, updated: List<T>, id: (T) -> String, changes: MutableMap<String, T?>,
    ): List<T> {
        val byId = updated.associateBy(id)
        return current.map { old -> byId[id(old)]?.also { changes[id(it)] = it } ?: old }
    }

    private fun <T> withRemoved(
        current: List<T>?, removedIds: List<String>, id: (T) -> String,
        changes: MutableMap<String, T?>,
    ): List<T>? {
        val ids = removedIds.toHashSet()
        ids.forEach { changes[it] = null }
        return current?.filter { id(it) !in ids }
    }

    /**
     * Hands every page's unsaved changes to [PageSaver] to write. Until [finishSaving], loads still
     * lay them over the database rows, which may or may not include them yet.
     */
    internal fun takeUnsaved(): Map<String, PageChanges> = synchronized(lock) {
        for ((pageId, changes) in unsaved) {
            saving.getOrPut(pageId) { PageChanges() }.putAll(changes)
        }
        unsaved.clear()
        HashMap(saving)
    }

    /** [pageId] has edits not in the database yet: unsaved, or being saved. */
    internal fun hasUnsavedEdits(pageId: String): Boolean = synchronized(lock) {
        pageId in unsaved || pageId in saving
    }

    /**
     * Ends the save started by [takeUnsaved]. The changes of [failedPageIds] become unsaved again,
     * under any newer ones made meanwhile, to be written by a later save. The saved changes of a
     * page whose rows are being read go to its load for the merge. [saveTimestamps] advances the
     * cached timestamp if it matched before the save and clears it otherwise. With
     * [wakeSaverOnFailure], a failed page wakes the saver, which retries it.
     */
    internal fun finishSaving(
        failedPageIds: Set<String>,
        saveTimestamps: Map<String, PageSaveTimestamps> = emptyMap(),
        wakeSaverOnFailure: Boolean = false,
    ) {
        synchronized(lock) {
            for ((pageId, changes) in saving) {
                if (pageId in failedPageIds) {
                    unsaved[pageId]?.let { changes.putAll(it) }
                    unsaved[pageId] = changes
                } else {
                    val entry = entries[pageId] ?: continue
                    entry.savedWhileLoading?.putAll(changes)
                    entry.tileReads.forEach { it.putAll(changes) }
                    saveTimestamps[pageId]?.let { timestamps ->
                        entry.cachedContentUpdatedAt = timestamps.after.takeIf {
                            entry.cachedContentUpdatedAt == timestamps.before
                        }
                    }
                }
            }
            saving.clear()
        }
        if (wakeSaverOnFailure && failedPageIds.isNotEmpty()) unsavedSignal.trySend(Unit)
    }

    // Id -> object resolution for the undo/redo path only. Builds a transient lookup from the list
    // (the single source of truth) per call; O(N) on a cold, user-initiated action. Hot paths
    // (render, eraser, selection) work on the list / spatial queries directly, never by id.
    fun getStrokes(strokeIds: List<String>, pageId: String): List<Stroke?> = synchronized(lock) {
        val byId = entries[pageId]?.strokes?.associateBy { it.id } ?: emptyMap()
        strokeIds.map { byId[it] }
    }

    fun getImages(imageIds: List<String>, pageId: String): List<Image?> = synchronized(lock) {
        val byId = entries[pageId]?.images?.associateBy { it.id } ?: emptyMap()
        imageIds.map { byId[it] }
    }


    // Assuming Rect uses 'left', 'top', 'right', 'bottom'
    // Uses the pure [isUsableLocked] rather than [validatePageDataLoaded]: a selection query must
    // not emit an event or start a repair coroutine as a side effect of asking.
    fun getImagesInRectangle(inPageCoordinates: Rect, id: String): List<Image>? {
        synchronized(lock) {
            if (!isUsableLocked(id)) return null
            val entry = entries[id] ?: return emptyList()
            touchLocked(entry)
            val imageList = entry.images ?: return emptyList()
            return imageList.filter { image ->
                image.x < inPageCoordinates.right && (image.x + image.width) > inPageCoordinates.left && image.y < inPageCoordinates.bottom && (image.y + image.height) > inPageCoordinates.top
            }
        }
    }

    /**
     * Strokes whose path enters [inPageCoordinates], or with [byBounds] those whose bounding box
     * overlaps it.
     */
    fun getStrokesInRectangle(inPageCoordinates: Rect, id: String, byBounds: Boolean): List<Stroke>? {
        synchronized(lock) {
            if (!isUsableLocked(id)) return null
            val entry = entries[id] ?: return emptyList()
            touchLocked(entry)
            val strokeList = entry.strokes ?: return emptyList()
            val r = inPageCoordinates
            return strokeList.filter { stroke ->
                if (byBounds) {
                    stroke.right > r.left && stroke.left < r.right && stroke.bottom > r.top && stroke.top < r.bottom
                } else {
                    strokeTouchesRect(stroke, r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())
                }
            }
        }
    }

    /** The page record for [pageId]. */
    suspend fun getPageRecord(pageId: String): Page? =
        appRepository.pageRepository.getById(pageId)

    /** Records what the view is opening before it tries to reuse a screen bitmap. */
    internal fun setBackgroundRequest(pageId: String, path: String, pageNumber: Int?, width: Int) {
        synchronized(lock) {
            val entry = getOrCreateEntryLocked(pageId)
            if (pageNumber != null) {
                val _ = requestBackgroundLocked(entry, path, pageNumber, width, keep = width..width)
            } else if (entry.backgroundRequest != null) {
                clearBackgroundRequestLocked(entry)
                backgroundFileWatcher.unwatchAsync(pageId)
                entry.backgroundIsNative = true
            }
        }
    }

    /** Returns the best ready bitmap and schedules missing work. Safe to call from the draw path. */
    internal fun backgroundForDraw(
        pageId: String,
        path: String,
        pageNumber: Int,
        width: Int,
        renderWidth: Int,
    ): Bitmap? =
        synchronized(lock) {
            val entry = getOrCreateEntryLocked(pageId)
            // Kept to the zoom shown, so a page zoomed out renders narrower again.
            val request = requestBackgroundLocked(entry, path, pageNumber, renderWidth, keep = width..renderWidth)
            val ready = entry.backgroundSource?.let(backgroundCache::get)
            val revision = entry.backgroundSource?.let { versionOfLocked(it.path).number }
            val enough = ready != null && ready.frame.revision == revision && ready.isWideEnough(width)
            val failed = entry.failedBackground?.takeIf { it.frame.revision == revision && it.renderWidth <= request.width }
            val now = SystemClock.elapsedRealtime()
            val canRetry = failed == null || now >= entry.checkBackgroundAfter
            if (!enough && canRetry && entry.backgroundJob?.isActive != true) {
                entry.checkBackgroundAfter = now + BACKGROUND_RECHECK_MS
                entry.backgroundJob = startBackgroundDraw(entry, request)
            }
            ready?.also { it.lastAccessSeq = ++bgAccessSeq }?.bitmap
        }

    private fun startBackgroundDraw(entry: PageCacheEntry, request: BackgroundRender): Job = dataLoadingScope.launch {
        val job = coroutineContext.job
        val loaded = try {
            loadBackground(entry, request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e("Loading background of ${entry.pageId} failed", e)
            null
        } finally {
            synchronized(lock) { if (entry.backgroundJob === job) entry.backgroundJob = null }
        }
        val repaint = synchronized(lock) { entry.pageId in held && wantsBackgroundLocked(entry, request) }
        if (loaded?.bitmap != null && repaint) CanvasEventBus.forceUpdate.emit(Unit)
    }

    /** Requests and waits for a page background on a worker. The render stays in the cache. */
    @IgnorableReturnValue
    internal suspend fun renderBackground(pageId: String, path: String, pageNumber: Int, renderWidth: Int): Bitmap? {
        val (entry, request) = synchronized(lock) {
            val entry = getOrCreateEntryLocked(pageId)
            entry to requestBackgroundLocked(entry, path, pageNumber, renderWidth)
        }
        return loadBackground(entry, request)?.bitmap
    }

    /**
     * Renders page [pageNumber] of [path] at least [renderWidth] wide into the shared background
     * cache, joining a decode under way, for a preview ahead of a page's opening. No page's
     * request changes: the page opening later finds the render there. Null if it failed.
     */
    @IgnorableReturnValue
    internal suspend fun warmBackground(path: String, pageNumber: Int, renderWidth: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            val source = BackgroundPage(canonicalPath(path), pageNumber)
            val version = synchronized(lock) { versionOfLocked(source.path) }
            if (!version.publish {}) return@withContext null
            decodeBackground(source, renderWidth, version, entry = null)?.bitmap
        }

    /**
     * Makes [entry] want page [pageNumber] of [path] rendered [width] wide, keeping a request for
     * that page whose width is in [keep].
     */
    private fun requestBackgroundLocked(
        entry: PageCacheEntry,
        path: String,
        pageNumber: Int,
        width: Int,
        keep: IntRange = width..Int.MAX_VALUE,
    ): BackgroundRender {
        val previous = entry.backgroundRequest
        if (previous != null && previous.path == path && previous.pageNumber == pageNumber) {
            if (previous.width in keep) return previous
        } else {
            clearBackgroundRequestLocked(entry)
        }
        entry.backgroundIsNative = false
        return BackgroundRender(path, pageNumber, width).also { entry.backgroundRequest = it }
    }

    private fun clearBackgroundRequestLocked(entry: PageCacheEntry) {
        entry.backgroundJob?.cancel()
        entry.backgroundJob = null
        entry.backgroundRequest = null
        entry.backgroundSource = null
        entry.failedBackground = null
        entry.checkBackgroundAfter = 0
        clearBitmapLocked(entry)
    }

    private fun wantsBackgroundLocked(entry: PageCacheEntry, request: BackgroundRender): Boolean {
        val wanted = entry.backgroundRequest ?: return false
        return entries[entry.pageId] === entry && wanted.path == request.path && wanted.pageNumber == request.pageNumber
    }

    private fun versionOfLocked(path: String): BackgroundVersion = backgroundVersions[path] ?: initialBackgroundVersion

    /**
     * Page loads, drawing and file replacement all join the same worker decode. The render stays
     * in the cache, so a caller that only loads it may ignore the result.
     */
    @IgnorableReturnValue
    private suspend fun loadBackground(
        entry: PageCacheEntry,
        request: BackgroundRender,
        expectedVersion: BackgroundVersion? = null,
    ): CachedBackground? = withContext(Dispatchers.IO) {
        val source = BackgroundPage(canonicalPath(request.path), request.pageNumber)
        val follows = synchronized(lock) {
            if (!wantsBackgroundLocked(entry, request)) return@withContext null
            entry.backgroundSource = source
            entry.followsBackgroundFile
        } && !isReceivedFile(source.path)
        val watched = follows && backgroundFileWatcher.watch(entry.pageId, request.path)
        val render = renderCurrentVersion(entry, request, source, expectedVersion)
        // A file that was missing when the load started is watched once it renders.
        if (follows && !watched && render?.bitmap != null) backgroundFileWatcher.watch(entry.pageId, request.path)
        render
    }

    /**
     * Renders [source] at its file's current version, and again if the file changes meanwhile. Null
     * once the page wants another background, when the version isn't [expectedVersion], when the
     * push that replaced the file was superseded, or when the file keeps changing.
     */
    private suspend fun renderCurrentVersion(
        entry: PageCacheEntry,
        request: BackgroundRender,
        source: BackgroundPage,
        expectedVersion: BackgroundVersion?,
    ): CachedBackground? {
        repeat(MAX_BACKGROUND_RENDERS) {
            val version = synchronized(lock) { versionOfLocked(source.path) }
            if (expectedVersion != null && version !== expectedVersion) return null
            if (!version.publish {}) return null
            val render = decodeBackground(source, request.width, version, entry)
            synchronized(lock) {
                if (versionOfLocked(source.path) !== version) return@repeat
                if (!wantsBackgroundLocked(entry, request)) return null
                entry.failedBackground = render?.takeIf { it.bitmap == null }
            }
            return render
        }
        return null
    }

    private suspend fun decodeBackground(
        source: BackgroundPage,
        width: Int,
        version: BackgroundVersion,
        entry: PageCacheEntry?,
        joinWider: Boolean = true,
    ): CachedBackground? {
        val failure = synchronized(lock) { failedRenderLocked(entry, source, width, version) }
        if (failure != null && !failure.fileChanged()) return failure
        val job = synchronized(lock) {
            backgroundCache[source]?.takeIf {
                it.frame.revision == version.number && it.isWideEnough(width)
            }?.let {
                it.lastAccessSeq = ++bgAccessSeq
                return it
            }
            // A decode of this revision at least as wide serves this one too.
            val joinable = if (joinWider) width..Int.MAX_VALUE else width..width
            backgroundDecodes.entries.firstOrNull { (decode, _) ->
                decode.source == source && decode.version === version && decode.width in joinable
            }?.value ?: startDecodeLocked(BackgroundDecode(source, width, version))
        }
        val result = job.await()
        // A wider render that failed may only have run out of memory, so this width is tried on its own.
        val widerFailed = result != null && result.bitmap == null && result.renderWidth > width
        return if (joinWider && widerFailed) decodeBackground(source, width, version, entry, joinWider = false) else result
    }

    /**
     * A render of [source] that failed at most [width] wide at [version], which fails again while the
     * file is unchanged. A wider one may only have run out of memory, so it doesn't count.
     */
    private fun failedRenderLocked(
        entry: PageCacheEntry?,
        source: BackgroundPage,
        width: Int,
        version: BackgroundVersion,
    ): CachedBackground? = listOfNotNull(entry?.failedBackground, backgroundCache[source]).firstOrNull {
        it.bitmap == null && it.frame.revision == version.number && it.renderWidth <= width
    }

    /** Decodes [decode] on a worker, and pools the render if its file is still at its version. */
    private fun startDecodeLocked(decode: BackgroundDecode): Deferred<CachedBackground?> {
        val (source, width, version) = decode
        return dataLoadingScope.async(Dispatchers.IO) {
            val rendered = CachedBackground(source.path, source.pageNumber, width, version.number)
            var result: CachedBackground? = null
            version.publish {
                synchronized(lock) {
                    if (versionOfLocked(source.path) === version) result = poolBackgroundLocked(source, rendered)
                }
            }
            result
        }.also { decoding ->
            backgroundDecodes[decode] = decoding
            decoding.invokeOnCompletion { synchronized(lock) { backgroundDecodes.remove(decode, decoding) } }
        }
    }

    private fun poolBackgroundLocked(source: BackgroundPage, rendered: CachedBackground): CachedBackground {
        val previous = backgroundCache[source]
        if (previous?.bitmap != null) {
            if (rendered.bitmap == null) return rendered // The old bitmap is still usable as a fallback.
            if (previous.frame.revision == rendered.frame.revision && previous.renderWidth >= rendered.renderWidth) return previous
        }
        rendered.lastAccessSeq = ++bgAccessSeq
        backgroundCache[source] = rendered
        trimBackgroundsLocked()
        return rendered
    }

    @VisibleForTesting
    internal fun getBackground(pageId: String): CachedBackground = synchronized(lock) {
        val source = entries[pageId]?.backgroundSource ?: return@synchronized CachedBackground.NONE
        backgroundCache[source]?.takeIf { pageId in held || it.frame.revision == versionOfLocked(source.path).number }
            ?.also { it.lastAccessSeq = ++bgAccessSeq } ?: CachedBackground.NONE
    }

    private fun collectBackgroundFileChanges() {
        dataLoadingScope.launch {
            var hintShownAt = -FILE_CHANGED_HINT_MS.toLong()
            backgroundFileWatcher.changedFiles.collect { paths ->
                val shown = refreshBackgrounds(paths)
                val now = SystemClock.elapsedRealtime()
                if (shown && now - hintShownAt >= FILE_CHANGED_HINT_MS) {
                    hintShownAt = now
                    appEventBus.tryEmit(AppEvent.ActionHint("Background file changed", FILE_CHANGED_HINT_MS))
                }
            }
        }
    }

    internal suspend fun refreshBackgrounds(paths: Set<String>): Boolean = withContext(Dispatchers.IO) {
        val files = paths.mapTo(HashSet(), ::canonicalPath)
        val shown = synchronized(lock) { invalidateBackgroundsLocked(files) }
        val _ = reloadVisibleBackgrounds(shown)
        shown.isNotEmpty()
    }

    /**
     * Puts the new version of the received file at [path] in place, in [ifCurrent], and renders it
     * for the pages on screen that show it and for [nextPageId]. False if [ifCurrent] refused or a
     * render failed. A page on screen whose background hasn't started loading isn't waited for: its
     * load renders the new version and repaints.
     */
    internal suspend fun refreshReceivedBackground(
        path: String,
        nextPageId: String?,
        ifCurrent: IfCurrent,
    ): Boolean = withContext(Dispatchers.IO) {
        val file = canonicalPath(path)
        var visible = emptyList<Pair<PageCacheEntry, BackgroundRender>>()
        var version = initialBackgroundVersion
        if (!ifCurrent {
                synchronized(lock) {
                    visible = invalidateBackgroundsLocked(setOf(file), ifCurrent)
                    version = versionOfLocked(file)
                }
            }
        ) return@withContext false

        val rendered = reloadVisibleBackgrounds(visible, version)
        val targetRendered = nextPageId == null || loadReceivedTarget(nextPageId, file, version)
        rendered && targetRendered
    }

    private suspend fun reloadVisibleBackgrounds(
        visible: List<Pair<PageCacheEntry, BackgroundRender>>,
        version: BackgroundVersion? = null,
    ): Boolean {
        var rendered = true
        for ((entry, request) in visible) {
            val result = loadBackground(entry, request, version)
            if (result?.bitmap == null && synchronized(lock) {
                    entry.pageId in held && wantsBackgroundLocked(entry, request)
                }
            ) rendered = false
        }
        if (visible.isNotEmpty() && (version == null || version.publish {})) CanvasEventBus.forceUpdate.emit(Unit)
        return rendered
    }

    private suspend fun loadReceivedTarget(pageId: String, file: String, version: BackgroundVersion): Boolean {
        val page = appRepository.pageRepository.getById(pageId) ?: return false
        val next = backgroundToLoad(page) ?: return true
        if (canonicalPath(next.path) != file) return true
        val (entry, request) = synchronized(lock) {
            val entry = getOrCreateEntryLocked(pageId)
            // Any width the page already asks for, but for the PDF page it shows now.
            entry to requestBackgroundLocked(entry, next.path, next.pageNumber, next.width, keep = 1..Int.MAX_VALUE)
        }
        return loadBackground(entry, request, version)?.bitmap != null
    }

    /** Checks for changes by other apps before a received page can reuse its screen bitmap. */
    @WorkerThread
    internal fun revalidateReceivedBackground(pageId: String) {
        ensureNotMainThread("revalidateReceivedBackground")
        val (source, cached, version) = synchronized(lock) {
            val source = entries[pageId]?.backgroundSource ?: return
            Triple(source, backgroundCache[source], versionOfLocked(source.path))
        }
        if (!isReceivedFile(source.path)) return
        // Without a render to compare, the next render reads the file anyway.
        if (cached == null || cached.frame.revision != version.number || !cached.fileChanged()) return
        version.publish {
            synchronized(lock) {
                // The page about to open loads its background next, so the pages shown need no reload.
                if (versionOfLocked(source.path) === version && backgroundCache[source] === cached) {
                    val _ = invalidateBackgroundsLocked(setOf(source.path), version.publishIfCurrent)
                }
            }
        }
    }

    /**
     * The render of page [pageNumber] of the background file at [path] in its current version, at
     * whatever width it is ready, without asking for one; null if there is none.
     */
    @WorkerThread
    internal fun readyBackground(path: String, pageNumber: Int): Bitmap? {
        ensureNotMainThread("readyBackground")
        val source = BackgroundPage(canonicalPath(path), pageNumber)
        return synchronized(lock) {
            backgroundCache[source]?.takeIf { it.frame.revision == versionOfLocked(source.path).number }?.bitmap
        }
    }

    /**
     * The last observed change to a file, including changes its on-disk metadata cannot distinguish.
     */
    @WorkerThread
    internal fun thumbnailBackgroundRevision(path: String): Long {
        ensureNotMainThread("thumbnailBackgroundRevision")
        val file = canonicalPath(path)
        return synchronized(lock) { versionOfLocked(file).number }
    }

    private fun invalidateBackgroundsLocked(
        files: Set<String>,
        ifCurrent: IfCurrent? = null,
    ): List<Pair<PageCacheEntry, BackgroundRender>> {
        val version = BackgroundVersion(++backgroundRevision, ifCurrent)
        for (file in files) backgroundVersions[file] = version
        return entries.values.mapNotNull { entry ->
            if (entry.backgroundSource?.path !in files) return@mapNotNull null
            clearBitmapLocked(entry)
            entry.backgroundRequest?.takeIf { entry.pageId in held }?.let { entry to it }
        }
    }

    /** Drops cached renders of these files and invalidates any work already decoding them. */
    internal fun dropBackgroundsOf(paths: Set<String>): Boolean {
        val files = paths.mapTo(HashSet(), ::canonicalPath)
        return synchronized(lock) {
            backgroundCache.keys.removeAll { it.path in files }
            invalidateBackgroundsLocked(files).isNotEmpty()
        }
    }

    /**
     * Puts [windowedBitmap], showing [targetPageId] at [viewport], on the shelf for the page's next
     * showing, if the page's data is loaded. The view no longer draws into it.
     */
    internal fun onExit(targetPageId: String, windowedBitmap: Bitmap, viewport: PageViewport, frame: BackgroundFrame?) {
        if (frame == null || !validatePageDataLoaded(targetPageId)) return
        synchronized(lock) {
            val entry = entries[targetPageId] ?: return
            if (isCurrentFrameLocked(entry, frame)) shelveBitmapLocked(entry, windowedBitmap, viewport, frame)
        }
    }

    /** --- cleaning and memory management ---- **/

    /**
     * Removes a page and all its resources; subtracts its bytes from the running total. Refuses to
     * remove a held page, and returns whether it removed the page. Must hold [lock].
     */
    @IgnorableReturnValue
    private fun removePageLocked(pageId: String): Boolean {
        if (pageId in held) {
            appEventBus.tryEmit(
                AppEvent.LogMessage(
                    reason = "PageDataManager.removePage",
                    message = "Cannot remove held page, there is a bug in code"
                )
            )
            return false
        }
        log.d("Removing page $pageId")
        val entry = entries.remove(pageId)
        if (entry != null) {
            entriesTotalBytes -= entry.sizeBytes
            entry.backgroundJob?.cancel()
            entry.tileLoadJob?.cancel()
            // Unlink and possibly drop the pooled background.
            val key = entry.backgroundSource
            if (key != null && entries.values.none { it.backgroundSource == key }) {
                backgroundCache.remove(key)
            }
        }
        // Lock-safe by contract: it enqueues and returns, touching no filesystem inline. That is the
        // whole reason eviction may stay under [lock].
        backgroundFileWatcher.unwatchAsync(pageId)
        assertTotalsLocked()
        return true
    }

    /** Locking wrapper for [removePageLocked]. */
    fun removePage(pageId: String): Boolean = synchronized(lock) { removePageLocked(pageId) }

    /**
     * Cancels and removes a currently loading page, unless it is held.
     */
    fun cancelLoadingPage(pageId: String) {
        dataLoadingScope.launch {
            log.d("Cancelling loading page: pageId=$pageId")
            synchronized(lock) {
                val entry = entries[pageId]
                if (entry?.loadJob?.isActive == true && pageId !in held) {
                    entry.loadJob?.cancel()
                    removePageLocked(pageId)
                }
            }
        }
    }

    /**
     * Cancels and removes every page still loading, except [ignoredPageIds] and held ones (see
     * [cancelLoadsExcept]).
     */
    fun cancelLoadingPages(ignoredPageIds: List<String> = listOf()) {
        dataLoadingScope.launch {
            log.d("Cancelling loading pages, ignoring: $ignoredPageIds")
            cancelLoadsExcept(ignoredPageIds.toSet())
        }
    }

    fun clearAllPages() {
        dataLoadingScope.launch {
            log.d("Clearing loaded pages")
            synchronized(lock) {
                for (id in entries.keys.toList()) {
                    entries[id]?.loadJob?.cancel()
                    removePageLocked(id)
                }
            }
        }
    }

    /** Resident MB currently held by the page cache (strokes/images + pooled backgrounds). */
    fun getUsedMemory(): Int = synchronized(lock) {
        (residentBytesLocked() / (1024 * 1024)).toInt()
    }

    /**
     * Evict unpinned pages, least-recently-used first, until the counted resident bytes fit the
     * heap budget.
     */
    fun trimToBudget() {
        synchronized(lock) { trimToBudgetLocked() }
    }

    private fun trimToBudgetLocked(protectPageId: String? = null) {
        val cap = budget.capBytes()
        // Page eviction is gated on stroke/image bytes only; backgrounds are trimmed on their
        // own budget line below. On a normal notebook strokes are tiny, so this evicts nothing
        // and the shown pages and their neighbours stay resident (no churn).
        val candidates = evictCandidatesLocked().let { list ->
            if (protectPageId == null) list
            else list.map { if (it.pageId == protectPageId) it.copy(pinned = true) else it }
        }
        val victims = selectEvictions(candidates, entriesTotalBytes, 0L, cap)
        if (victims.isNotEmpty())
            log.d("trimToBudget evicting ${victims.size} page(s): $victims (cap=${cap / 1024 / 1024}MB)")
        victims.forEach { removePageLocked(it) }
        trimBackgroundsLocked()
        assertTotalsLocked()
    }

    /** Drop every unpinned page (used on real device-memory pressure / backgrounding). */
    private fun dropAllUnpinned() {
        synchronized(lock) {
            val victims = entries.filter { (id, e) -> !isPinnedLocked(id, e) }.keys.toList()
            log.d("dropAllUnpinned evicting ${victims.size} page(s)")
            victims.forEach { removePageLocked(it) }
        }
        tilePreviews.clearCache()
    }

    /** Trims the cache on [context]'s memory signals; returns the callbacks registered. */
    @IgnorableReturnValue
    fun registerComponentCallbacks(context: Context): ComponentCallbacks2 {
        val callbacks = object : ComponentCallbacks2 {
            @Suppress("DEPRECATION")
            override fun onTrimMemory(level: Int) {
                log.d("onTrimMemory: $level, usedMB: ${getUsedMemory()}")
                when (level) {
                    // Backgrounded / fully trimmed → drop everything we can.
                    ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
                    ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> dropAllUnpinned()
                    // Any other pressure level → shrink back to the heap budget.
                    else -> {
                        trimToBudget()
                        tilePreviews.trimCache()
                    }
                }
            }

            override fun onConfigurationChanged(newConfig: Configuration) {
                // No action needed for config changes
            }

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() {
                dropAllUnpinned()
            }
        }
        context.registerComponentCallbacks(callbacks)
        return callbacks
    }
}

private const val MAX_SQL_ARGS = 900
private const val TILE_LOAD_SETTLE_MS = 100L

private fun InkBounds.intersects(r: Rect): Boolean = left < r.right && right > r.left && top < r.bottom && bottom > r.top

private fun Rect.toTileRect(): TileRect = TileRect(left, top, right, bottom)

/** About what [page] shows when it opens, before a view tells. */
private fun openingArea(page: Page) =
    Rect(page.positionX, page.positionY, page.positionX + screenShortSide, page.positionY + screenLongSide)
