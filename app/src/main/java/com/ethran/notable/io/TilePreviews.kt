package com.ethran.notable.io

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.util.LruCache
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.createBitmap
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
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
private const val TILES_DIR = "tiles"
private const val EXTENSION = ".png"
private const val TEMP_SUFFIX = ".tmp"
private const val PRIORITY_VISIBLE = 0
private const val PRIORITY_LOOKAHEAD = 1
private const val REFRESH_YIELD_MS = 50L

// Leave one core for UI / pen input while scaling preview decode and render with available cores.
private val PREVIEW_WORKERS = (Runtime.getRuntime().availableProcessors() - 1).coerceAtLeast(1)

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
 * Low-resolution pictures of tiles, drawn where a tile's strokes are not loaded: a PNG per tile in
 * `cacheDir/tiles/<pageId>/<tileId>.png`, and the latest ones decoded in memory.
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
        val onReady: () -> Unit,
    )

    private val log = ShipBook.getLogger("TilePreviews")
    private val root = File(context.cacheDir, TILES_DIR)
    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(PREVIEW_WORKERS))
    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val cache = object : LruCache<String, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    private val queueLock = Any()
    private val pending = LinkedHashMap<String, PendingRequest>()
    private val inFlight = HashSet<String>()

    // Tiles confirmed to have no preview to make (gone, empty, or dirty).
    private val missing = HashSet<String>()
    private var workersStarted = false
    private val workSignal = Channel<Unit>(capacity = PREVIEW_WORKERS)

    // Tiles currently being rendered to disk, shared across [request] and [refresh] so two workers
    // never duplicate the same render or race on the file.
    private val rendering = HashMap<String, CompletableDeferred<Unit>>()

    /** The decoded preview of [tileId], if in memory. Doesn't block. */
    fun cached(tileId: String): Bitmap? = cache.get(tileId)

    /** Clears all decoded previews from memory; files on disk remain. */
    fun clearCache() = cache.evictAll()

    /** Shrinks the in-memory preview cache to half its normal size under memory pressure. */
    fun trimCache() = cache.trimToSize(CACHE_BYTES / 2)

    /**
     * Brings the preview of [pageId]'s [tileId] into memory in the background, rendering it first
     * if it has none, then calls [onReady]. Does nothing for one in memory or on its way.
     */
    fun request(pageId: String, tileId: String, onReady: () -> Unit) {
        if (cache.get(tileId) != null) return
        val wake = synchronized(queueLock) {
            if (tileId in inFlight || tileId in missing) return
            val existing = pending[tileId]
            if (existing != null && existing.priority <= PRIORITY_VISIBLE) return
            pending[tileId] = PendingRequest(pageId, tileId, PRIORITY_VISIBLE, 0, onReady)
            ensureWorkersStartedLocked()
            true
        }
        if (wake) workSignal.trySend(Unit)
    }

    /**
     * Replaces queued preview work for [pageId] with [visible] tiles first and [lookahead] tiles
     * next. Tiles scrolled past are dropped before starting so fast scrolling never stalls behind
     * stale work.
     */
    fun setViewport(pageId: String, visible: List<Target>, lookahead: List<Target>) {
        val toWake = synchronized(queueLock) {
            pending.entries.removeAll { it.value.pageId == pageId }
            var added = 0
            visible.forEachIndexed { order, target ->
                if (enqueueLocked(pageId, target, PRIORITY_VISIBLE, order)) added++
            }
            lookahead.forEachIndexed { order, target ->
                if (enqueueLocked(pageId, target, PRIORITY_LOOKAHEAD, order)) added++
            }
            if (added > 0) ensureWorkersStartedLocked()
            added.coerceAtMost(PREVIEW_WORKERS)
        }
        repeat(toWake) { workSignal.trySend(Unit) }
    }

    private fun enqueueLocked(pageId: String, target: Target, priority: Int, order: Int): Boolean {
        val id = target.tileId
        val alreadyHandled = id in pending || id in inFlight || id in missing
        if (alreadyHandled || cache.get(id) != null) return false
        pending[id] = PendingRequest(pageId, id, priority, order, target.onReady)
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
        val next = pending.values.minWithOrNull(compareBy<PendingRequest>({ it.priority }, { it.order }))
            ?: return null
        pending.remove(next.tileId)
        inFlight += next.tileId
        next
    }

    private fun hasForegroundWork(): Boolean = synchronized(queueLock) {
        pending.isNotEmpty() || inFlight.isNotEmpty()
    }

    private suspend fun workerLoop() {
        while (true) {
            val job = takeNextPending()
            if (job == null) {
                workSignal.receive()
                continue
            }
            var failed = false
            val bitmap = try {
                load(job.pageId, job.tileId)
            } catch (e: CancellationException) {
                synchronized(queueLock) { inFlight -= job.tileId }
                throw e
            } catch (e: Exception) {
                failed = true
                log.e("Preview of tile ${job.tileId} of page ${job.pageId} failed", e)
                null
            }
            synchronized(queueLock) {
                inFlight -= job.tileId
                if (bitmap == null && !failed) missing += job.tileId
            }
            if (bitmap != null) {
                cache.put(job.tileId, bitmap)
                job.onReady()
            }
        }
    }

    /**
     * Renders the previews [pageId]'s tiles miss, in the background, and deletes those of tiles it
     * no longer has. Called after the tiles were fitted. Yields while interactive previews are loading.
     */
    fun refresh(pageId: String) {
        refreshScope.launch {
            try {
                refreshPage(pageId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.e("Previews of page $pageId failed", e)
            }
        }
    }

    private suspend fun refreshPage(pageId: String) {
        val dir = pageFolder(root, pageId) ?: return
        val tiles = db.tileDao().countedTilesOf(pageId)
        val ids = tiles.mapTo(HashSet()) { it.tile.id }
        // Only remove completed PNGs for gone tiles; leave in-flight temp files alone.
        dir.listFiles()
            ?.filter { it.name.endsWith(EXTENSION) && it.name.removeSuffix(EXTENSION) !in ids }
            ?.forEach { it.delete() }
        var rendered = 0
        for (counted in tiles) {
            if (counted.dirty || counted.tile.strokeCount == 0) continue
            val tileId = counted.tile.id
            val file = File(dir, tileId + EXTENSION)
            if (file.exists()) continue
            while (hasForegroundWork()) delay(REFRESH_YIELD_MS)
            if (renderToDiskIfIdle(pageId, tileId, file)) rendered++
        }
        if (rendered > 0) log.d("Rendered $rendered tile preview(s) of page $pageId")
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
    private suspend fun renderToDiskIfIdle(pageId: String, tileId: String, file: File): Boolean {
        val gate = synchronized(rendering) {
            if (tileId in rendering) return false
            CompletableDeferred<Unit>().also { rendering[tileId] = it }
        }
        return try {
            if (file.exists()) return false
            val bitmap = render(pageId, tileId, file) ?: return false
            bitmap.recycle()
            true
        } finally {
            synchronized(rendering) { rendering.remove(tileId) }
            gate.complete(Unit)
        }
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
