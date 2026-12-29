package com.ethran.notable.io

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.os.SystemClock
import android.util.LruCache
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.room.withTransaction
import com.ethran.notable.data.db.AppDatabase
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.toPlacedTile
import com.ethran.notable.data.db.withNormalizedPressure
import com.ethran.notable.data.tiles.InkBounds
import com.ethran.notable.editor.drawing.StrokeRenderers
import dagger.hilt.android.qualifiers.ApplicationContext
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** How large a tile's preview is drawn, against its ink on the page. */
const val TILE_PREVIEW_SCALE = 0.25f

private const val MAX_PREVIEW_SIDE = 1024
private const val CACHE_BYTES = 12 * 1024 * 1024
private const val SCRUB_CACHE_BYTES = 16 * 1024 * 1024
private const val SCRUB_CACHE_BUDGET = SCRUB_CACHE_BYTES * 7 / 8
private const val SCRUB_SAMPLE_SIZE = 2
private const val TILES_DIR = "tiles"
private const val EXTENSION = ".png"
private const val TEMP_SUFFIX = ".tmp"
private const val PRIORITY_VISIBLE = 0
private const val PRIORITY_LOOKAHEAD = 1
private const val PRIORITY_WARM = 2
private const val REFRESH_YIELD_MS = 50L

// Leave one core for UI / pen input while scaling interactive preview decode across available cores.
private val PREVIEW_WORKERS = (Runtime.getRuntime().availableProcessors() - 1).coerceAtLeast(1)

// Cap one-shot missing-PNG generation at 4 workers: past 4, stroke deserialization GC and SQLite
// transaction serialization saturate throughput without further speedup.
private val REFRESH_WORKERS = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)

/** Where the preview of a tile with [ink] lies on its page, in page pixels. */
fun previewArea(ink: InkBounds): Rect =
    Rect(floor(ink.left).toInt() - 1, floor(ink.top).toInt() - 1, ceil(ink.right).toInt() + 1, ceil(ink.bottom).toInt() + 1)

/** [strokes] drawn over [area] of their page at [TILE_PREVIEW_SCALE], or smaller for a very large area. */
internal fun drawPreview(area: Rect, strokes: List<Stroke>): Bitmap {
    val scale = min(TILE_PREVIEW_SCALE, MAX_PREVIEW_SIDE.toFloat() / max(area.width(), area.height()))
    val bitmap = createBitmap(
        ceil(area.width() * scale).toInt().coerceAtLeast(1),
        ceil(area.height() * scale).toInt().coerceAtLeast(1),
    )
    val canvas = Canvas(bitmap)
    canvas.scale(scale, scale)
    val offset = Offset(-area.left.toFloat(), -area.top.toFloat())
    strokes.forEach { StrokeRenderers.current.drawStroke(canvas, it, offset) }
    return bitmap
}

/**
 * Low-resolution pictures of tiles, drawn where a tile's strokes are not loaded: a ¼-scale PNG per
 * tile in `cacheDir/tiles/<pageId>/<tileId>.png`, kept in memory in two tiers:
 * - [cache]: crisp ¼-scale previews for visible and look-ahead tiles (12 MiB).
 * - [scrubCache]: whole-page ⅛-scale previews decoded with `inSampleSize = 2` (16 MiB), warmed
 *   when a page opens so fast scroll-strip scrubbing hits RAM with zero blank frames.
 *
 * A tile keeps its id only while it holds the same strokes, so a tile's preview never goes stale.
 * Only a tile some of whose strokes left it since it was tiled has none: it must load.
 */
@Singleton
class TilePreviews @Inject constructor(
    @ApplicationContext context: Context,
    private val db: AppDatabase,
) {
    /** A tile preview to load into memory, with [onReady] called once cached. */
    class Target(val tileId: String, val onReady: () -> Unit)

    private class PendingRequest(
        val pageId: String,
        val tileId: String,
        val priority: Int,
        val order: Int,
        val generation: Long,
        val onReady: () -> Unit,
    )

    private val log = ShipBook.getLogger("TilePreviews")
    private val root = File(context.cacheDir, TILES_DIR)
    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(PREVIEW_WORKERS))
    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(REFRESH_WORKERS))
    private val cache = object : LruCache<String, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val scrubCache = object : LruCache<String, Bitmap>(SCRUB_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    private val queueLock = Any()
    private val pending = LinkedHashMap<String, PendingRequest>()
    private val inFlight = HashMap<String, Int>()

    // Tiles confirmed to have no preview to make (gone, empty, or dirty).
    private val missing = HashSet<String>()
    private var workersStarted = false
    private val workSignal = Channel<Unit>(capacity = PREVIEW_WORKERS)

    @Volatile
    private var warmedPageId: String? = null
    private var warmGeneration = 0L
    private var warmBytes = 0L
    private var warmRefreshJob: Job? = null

    // Tiles currently being rendered to disk, shared across [request] and [refresh] so two workers
    // never duplicate the same render or race on the file.
    private val rendering = HashMap<String, CompletableDeferred<Unit>>()

    /** The best decoded preview of [tileId] in memory (¼-scale if present, else ⅛-scale). Doesn't block. */
    fun cached(tileId: String): Bitmap? = cache.get(tileId) ?: scrubCache.get(tileId)

    /** Whether the crisp ¼-scale preview of [tileId] is already in memory. */
    fun hasFullPreview(tileId: String): Boolean = cache.get(tileId) != null

    /** Whether [warmPage] has already been started for [pageId] since the last page switch or cache clear. */
    fun isWarmedFor(pageId: String): Boolean = warmedPageId == pageId

    /** Clears all decoded previews from memory and cancels in-flight warm-up; files on disk remain. */
    fun clearCache() {
        synchronized(queueLock) {
            warmedPageId = null
            warmGeneration++
            warmBytes = 0L
            pending.entries.removeAll { it.value.priority == PRIORITY_WARM }
            warmRefreshJob?.cancel()
            warmRefreshJob = null
        }
        cache.evictAll()
        scrubCache.evictAll()
    }

    /** Shrinks the in-memory preview caches to half their normal size under memory pressure. */
    fun trimCache() {
        cache.trimToSize(CACHE_BYTES / 2)
        scrubCache.trimToSize(SCRUB_CACHE_BYTES / 2)
    }

    /**
     * Brings the crisp ¼-scale preview of [pageId]'s [tileId] into memory in the background,
     * rendering it first if it has none, then calls [onReady]. Does nothing for one already at
     * ¼-scale in memory or on its way.
     */
    fun request(pageId: String, tileId: String, onReady: () -> Unit) {
        if (cache.get(tileId) != null) return
        val wake = synchronized(queueLock) {
            if (tileId in missing || (inFlight[tileId] ?: Int.MAX_VALUE) <= PRIORITY_VISIBLE) return
            val existing = pending[tileId]
            if (existing != null && existing.priority <= PRIORITY_VISIBLE) return
            pending[tileId] = PendingRequest(pageId, tileId, PRIORITY_VISIBLE, 0, 0L, onReady)
            ensureWorkersStartedLocked()
            true
        }
        if (wake) workSignal.trySend(Unit)
    }

    /**
     * Replaces queued foreground preview work for [pageId] with [visible] tiles first and
     * [lookahead] tiles next. Tiles scrolled past are dropped before starting so fast scrolling
     * never stalls behind stale work, while lower-priority whole-page warm-up stays queued behind.
     */
    fun setViewport(pageId: String, visible: List<Target>, lookahead: List<Target>) {
        val toWake = synchronized(queueLock) {
            pending.entries.removeAll { it.value.pageId == pageId && it.value.priority < PRIORITY_WARM }
            var added = 0
            visible.forEachIndexed { order, target ->
                if (enqueueForegroundLocked(pageId, target, PRIORITY_VISIBLE, order)) added++
            }
            lookahead.forEachIndexed { order, target ->
                if (enqueueForegroundLocked(pageId, target, PRIORITY_LOOKAHEAD, order)) added++
            }
            if (added > 0) ensureWorkersStartedLocked()
            added.coerceAtMost(PREVIEW_WORKERS)
        }
        repeat(toWake) { workSignal.trySend(Unit) }
    }

    /**
     * Warms [pageId]'s whole-page ⅛-scale [scrubCache] in the background (nearest tiles first, up
     * to [SCRUB_CACHE_BUDGET]), and runs a one-time background pass to generate any PNG previews
     * missing on disk for [pageId]. Cancels any previous page's warm-up.
     */
    fun warmPage(pageId: String, targets: List<Target>) {
        if (targets.isEmpty()) return
        val generation: Long
        val toWake = synchronized(queueLock) {
            pending.entries.removeAll { it.value.priority == PRIORITY_WARM }
            warmedPageId = pageId
            generation = ++warmGeneration
            warmBytes = 0L
            warmRefreshJob?.cancel()
            var added = 0
            targets.forEachIndexed { order, target ->
                if (enqueueWarmLocked(pageId, target, order, generation)) added++
            }
            if (added > 0) ensureWorkersStartedLocked()
            val preferredOrder = targets.map { it.tileId }
            warmRefreshJob = refreshScope.launch {
                try {
                    refreshPage(pageId, scrubGeneration = generation, preferredOrder = preferredOrder)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.e("Warm preview generation for page $pageId failed", e)
                }
            }
            added.coerceAtMost(PREVIEW_WORKERS)
        }
        repeat(toWake) { workSignal.trySend(Unit) }
    }

    private fun enqueueForegroundLocked(pageId: String, target: Target, priority: Int, order: Int): Boolean {
        val id = target.tileId
        if (id in missing || cache.get(id) != null) return false
        if ((inFlight[id] ?: Int.MAX_VALUE) <= priority) return false
        val existing = pending[id]
        if (existing != null && existing.priority <= priority) return false
        pending[id] = PendingRequest(pageId, id, priority, order, 0L, target.onReady)
        return true
    }

    private fun enqueueWarmLocked(pageId: String, target: Target, order: Int, generation: Long): Boolean {
        val id = target.tileId
        val alreadyHandled = id in pending || id in inFlight || id in missing
        if (alreadyHandled || scrubCache.get(id) != null) return false
        pending[id] = PendingRequest(pageId, id, PRIORITY_WARM, order, generation, target.onReady)
        return true
    }

    private fun ensureWorkersStartedLocked() {
        if (workersStarted) return
        workersStarted = true
        repeat(PREVIEW_WORKERS) {
            workerScope.launch { workerLoop() }
        }
    }

    private fun takeNextPending(): PendingRequest? = synchronized(queueLock) {
        val next = pending.values
            .filter { it.tileId !in inFlight }
            .minWithOrNull(compareBy<PendingRequest>({ it.priority }, { it.order }))
            ?: return null
        pending.remove(next.tileId)
        inFlight[next.tileId] = next.priority
        next
    }

    private fun finishInFlight(job: PendingRequest, markMissing: Boolean) {
        val wakeUpgrade = synchronized(queueLock) {
            inFlight.remove(job.tileId)
            if (markMissing) missing += job.tileId
            job.tileId in pending
        }
        if (wakeUpgrade) workSignal.trySend(Unit)
    }

    private fun hasForegroundWork(): Boolean = synchronized(queueLock) {
        inFlight.values.any { it < PRIORITY_WARM } || pending.values.any { it.priority < PRIORITY_WARM }
    }

    private suspend fun workerLoop() {
        while (true) {
            val job = takeNextPending()
            if (job == null) {
                workSignal.receive()
                continue
            }
            if (job.priority == PRIORITY_WARM) runWarmJob(job) else runForegroundJob(job)
        }
    }

    private fun runWarmJob(job: PendingRequest) {
        try {
            val active = synchronized(queueLock) {
                job.generation == warmGeneration && warmBytes < SCRUB_CACHE_BUDGET
            }
            if (!active) return
            val bitmap = decodeScrubFromDisk(job.pageId, job.tileId) ?: return
            if (putScrubIfCurrent(job.generation, job.tileId, bitmap)) job.onReady()
        } catch (e: Exception) {
            log.e("Warm preview decode of tile ${job.tileId} failed", e)
        } finally {
            finishInFlight(job, markMissing = false)
        }
    }

    private suspend fun runForegroundJob(job: PendingRequest) {
        var failed = false
        val bitmap = try {
            load(job.pageId, job.tileId)
        } catch (e: CancellationException) {
            finishInFlight(job, markMissing = false)
            throw e
        } catch (e: Exception) {
            failed = true
            log.e("Preview of tile ${job.tileId} of page ${job.pageId} failed", e)
            null
        }
        finishInFlight(job, markMissing = bitmap == null && !failed)
        if (bitmap != null) {
            cache.put(job.tileId, bitmap)
            job.onReady()
        }
    }

    private fun putScrubIfCurrent(generation: Long, tileId: String, bitmap: Bitmap): Boolean {
        val bytes = bitmap.allocationByteCount.toLong()
        val keep = synchronized(queueLock) {
            if (generation != warmGeneration || warmBytes >= SCRUB_CACHE_BUDGET) {
                false
            } else {
                warmBytes += bytes
                true
            }
        }
        if (!keep) {
            bitmap.recycle()
            return false
        }
        scrubCache.put(tileId, bitmap)
        return true
    }

    /**
     * Renders the previews [pageId]'s tiles miss, in the background, and deletes those of tiles it
     * no longer has. Called after the tiles were fitted. Yields while interactive previews are loading.
     */
    fun refresh(pageId: String) {
        refreshScope.launch {
            try {
                refreshPage(pageId, scrubGeneration = null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.e("Previews of page $pageId failed", e)
            }
        }
    }

    private suspend fun refreshPage(
        pageId: String,
        scrubGeneration: Long?,
        preferredOrder: List<String> = emptyList(),
    ) {
        val dir = pageFolder(root, pageId) ?: return
        val tiles = db.tileDao().countedTilesOf(pageId)
        deleteGoneTilePreviews(dir, tiles.mapTo(HashSet()) { it.tile.id })
        val work = orderTilesForRefresh(tiles, preferredOrder)
        if (work.isEmpty()) return

        val startMs = SystemClock.elapsedRealtime()
        val next = AtomicInteger()
        val rendered = AtomicInteger()
        val workers = REFRESH_WORKERS.coerceAtMost(work.size)
        coroutineScope {
            repeat(workers) {
                launch {
                    refreshWorker(pageId, dir, work, next, rendered, scrubGeneration)
                }
            }
        }
        val count = rendered.get()
        if (count > 0) {
            log.d("Rendered $count tile preview(s) of page $pageId in ${SystemClock.elapsedRealtime() - startMs} ms")
        }
    }

    private fun orderTilesForRefresh(
        tiles: List<com.ethran.notable.data.db.CountedTile>,
        preferredOrder: List<String>,
    ): List<String> {
        val rank = preferredOrder.withIndex().associate { (i, id) -> id to i }
        return tiles
            .filter { !it.dirty && it.tile.strokeCount > 0 }
            .sortedBy { rank[it.tile.id] ?: Int.MAX_VALUE }
            .map { it.tile.id }
    }

    private suspend fun refreshWorker(
        pageId: String,
        dir: File,
        work: List<String>,
        next: AtomicInteger,
        rendered: AtomicInteger,
        scrubGeneration: Long?,
    ) {
        while (true) {
            val index = next.getAndIncrement()
            if (index >= work.size) break
            val tileId = work[index]
            val file = File(dir, tileId + EXTENSION)
            if (file.exists()) {
                warmExistingForScrub(pageId, tileId, scrubGeneration)
                continue
            }
            while (hasForegroundWork()) delay(REFRESH_YIELD_MS)
            if (renderToDiskIfIdle(pageId, tileId, file, scrubGeneration)) {
                rendered.incrementAndGet()
            }
        }
    }

    private fun deleteGoneTilePreviews(dir: File, liveIds: Set<String>) {
        // Only remove completed PNGs for gone tiles; leave in-flight temp files alone.
        dir.listFiles()
            ?.filter { it.name.endsWith(EXTENSION) && it.name.removeSuffix(EXTENSION) !in liveIds }
            ?.forEach { it.delete() }
    }

    private fun warmExistingForScrub(pageId: String, tileId: String, scrubGeneration: Long?) {
        if (scrubGeneration == null || scrubCache.get(tileId) != null || !isWarmActive(scrubGeneration)) return
        decodeScrubFromDisk(pageId, tileId)?.let { val _ = putScrubIfCurrent(scrubGeneration, tileId, it) }
    }

    private fun isWarmActive(generation: Long): Boolean = synchronized(queueLock) {
        generation == warmGeneration && warmBytes < SCRUB_CACHE_BUDGET
    }

    /** Deletes the previews of pages not in [existingPageIds], and stale temp files. Not on the main thread. */
    fun deleteMissingPages(existingPageIds: Set<String>) {
        val folders = root.listFiles()?.filter { it.isDirectory }.orEmpty()
        folders.filter { it.name !in existingPageIds }.forEach { it.deleteRecursively() }
        if (synchronized(rendering) { rendering.isEmpty() }) {
            folders.filter { it.name in existingPageIds }.forEach { dir ->
                dir.listFiles()?.filter { it.name.endsWith(TEMP_SUFFIX) }?.forEach { it.delete() }
            }
        }
    }

    private fun decodeScrubFromDisk(pageId: String, tileId: String): Bitmap? {
        val file = pageFolder(root, pageId)?.let { File(it, tileId + EXTENSION) } ?: return null
        if (!file.exists()) return null
        val options = BitmapFactory.Options().apply { inSampleSize = SCRUB_SAMPLE_SIZE }
        return BitmapFactory.decodeFile(file.path, options)
    }

    private suspend fun load(pageId: String, tileId: String): Bitmap? {
        val file = pageFolder(root, pageId)?.let { File(it, tileId + EXTENSION) } ?: return null
        if (file.exists()) BitmapFactory.decodeFile(file.path)?.let { return it }
        return renderOrJoin(pageId, tileId, file)
    }

    // Joins an in-flight render of [tileId] if one is running; otherwise renders and returns the bitmap.
    private suspend fun renderOrJoin(pageId: String, tileId: String, file: File): Bitmap? {
        val existing: CompletableDeferred<Unit>?
        val owned: CompletableDeferred<Unit>?
        synchronized(rendering) {
            val active = rendering[tileId]
            if (active != null) {
                existing = active
                owned = null
            } else {
                existing = null
                owned = CompletableDeferred<Unit>().also { rendering[tileId] = it }
            }
        }
        if (existing != null) {
            existing.await()
            if (file.exists()) BitmapFactory.decodeFile(file.path)?.let { return it }
            return renderOrJoin(pageId, tileId, file)
        }
        val gate = owned!!
        return try {
            if (file.exists()) BitmapFactory.decodeFile(file.path)?.let { return it }
            render(pageId, tileId, file)
        } finally {
            synchronized(rendering) { rendering.remove(tileId) }
            gate.complete(Unit)
        }
    }

    // Renders [tileId] to [file] unless another worker is already rendering it; returns whether it rendered.
    private suspend fun renderToDiskIfIdle(
        pageId: String,
        tileId: String,
        file: File,
        scrubGeneration: Long?,
    ): Boolean {
        val gate = synchronized(rendering) {
            if (tileId in rendering) return false
            CompletableDeferred<Unit>().also { rendering[tileId] = it }
        }
        return try {
            if (file.exists()) return false
            val bitmap = render(pageId, tileId, file) ?: return false
            if (scrubGeneration != null) {
                val scrub = downsampleForScrub(bitmap)
                val _ = putScrubIfCurrent(scrubGeneration, tileId, scrub)
                if (scrub !== bitmap) bitmap.recycle()
            } else {
                bitmap.recycle()
            }
            true
        } finally {
            synchronized(rendering) { rendering.remove(tileId) }
            gate.complete(Unit)
        }
    }

    private fun downsampleForScrub(bitmap: Bitmap): Bitmap {
        val w = (bitmap.width / SCRUB_SAMPLE_SIZE).coerceAtLeast(1)
        val h = (bitmap.height / SCRUB_SAMPLE_SIZE).coerceAtLeast(1)
        return bitmap.scale(w, h)
    }

    // Null for a tile that is gone, has no ink, or lost strokes since it was tiled.
    private suspend fun render(pageId: String, tileId: String, file: File): Bitmap? {
        val dao = db.tileDao()
        val read = db.withTransaction {
            val tile = dao.tile(tileId)?.takeIf { it.pageId == pageId } ?: return@withTransaction null
            if (dao.tiledCount(tileId) != tile.strokeCount) return@withTransaction null
            tile to dao.strokesOf(listOf(tileId)).map { it.stroke.withNormalizedPressure() }
        } ?: return null
        val ink = read.first.toPlacedTile().inkBounds ?: return null
        val bitmap = drawPreview(previewArea(ink), read.second)
        write(bitmap, file)
        return bitmap
    }

    private fun write(bitmap: Bitmap, file: File) {
        val dir = file.parentFile ?: return
        dir.mkdirs()
        val staging = File.createTempFile("${file.name}.", TEMP_SUFFIX, dir)
        val written = try {
            staging.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } catch (e: Exception) {
            staging.delete()
            throw e
        }
        if (!written || !staging.renameTo(file)) {
            staging.delete()
            log.w("Writing preview ${file.name} failed")
        }
    }
}
