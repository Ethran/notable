package com.ethran.notable.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.ui.geometry.Offset
import com.ethran.notable.io.renderPdfClips
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt

/** Up to this zoom the page's whole background bitmap is sharp enough; above it, clip tiles are rendered. */
const val PDF_BASE_SCALE = 1f

/** The sharpest clip tiles get, in rendered pixels per page pixel. */
const val PDF_MAX_CLIP_SCALE = 4f

/** Side of a clip tile, in rendered pixels. */
const val PDF_CLIP_TILE = 512

/** How long the view stays still before its clip tiles are rendered. */
private const val SETTLE_MS = 150L

/** A cell of the grid of clip tiles over a page laid out at some width: its place and its pixels there. */
internal data class ClipCell(val column: Int, val row: Int, val left: Int, val top: Int, val right: Int, val bottom: Int)

/**
 * The cells of [tile] rendered pixels that cover [left], [top], [right], [bottom] (page pixels) of a
 * PDF page drawn [pageWidth] page pixels wide and rendered [renderWidth] pixels wide. Only cells
 * across the page's width; those below its bottom come back too, and the renderer drops them.
 */
internal fun clipCells(
    left: Int, top: Int, right: Int, bottom: Int,
    pageWidth: Int, renderWidth: Int, tile: Int = PDF_CLIP_TILE,
): List<ClipCell> {
    if (pageWidth <= 0 || renderWidth <= 0) return emptyList()
    val k = renderWidth.toDouble() / pageWidth
    val x0 = (left.coerceAtLeast(0) * k).let { floor(it).toInt() }
    val x1 = (right.coerceAtMost(pageWidth) * k).let { ceil(it).toInt() }.coerceAtMost(renderWidth)
    val y0 = (top.coerceAtLeast(0) * k).let { floor(it).toInt() }
    val y1 = (bottom * k).let { ceil(it).toInt() }
    if (x1 <= x0 || y1 <= y0) return emptyList()
    val cells = ArrayList<ClipCell>()
    for (row in y0 / tile..(y1 - 1) / tile) for (column in x0 / tile..(x1 - 1) / tile) {
        cells += ClipCell(column, row, column * tile, row * tile, min((column + 1) * tile, renderWidth), (row + 1) * tile)
    }
    return cells
}

/** Which PDF page a page shows as its background, how wide, and at which revision of the file. */
internal data class PdfClipSource(
    val pageId: String,
    val path: String,
    val pageNumber: Int,
    val pageWidth: Int,
    val revision: Long,
)

/**
 * Full-quality parts of the PDF background of the page on screen, drawn over its whole-page
 * bitmap, which is rendered no sharper than [PDF_BASE_SCALE]. Once the view has settled for a
 * moment, at a zoom above that, the tiles it shows are rendered at that zoom (at most
 * [PDF_MAX_CLIP_SCALE]), and the others are dropped. While the view moves, the whole-page bitmap
 * shows alone where tiles are missing. Holds one page's tiles at a time.
 */
internal class PdfClipTiles(
    private val scope: CoroutineScope,
    private val muPdf: () -> Boolean,
    private val onReady: (pageId: String, area: Rect) -> Unit,
) {
    private val log = ShipBook.getLogger("PdfClipTiles")

    private class Tile(val renderWidth: Int, val area: RectF, val bitmap: Bitmap)

    private data class Wanted(val source: PdfClipSource, val renderWidth: Int, val shown: Rect)

    private val lock = Any()
    private var source: PdfClipSource? = null
    private var wanted: Wanted? = null
    private var tiles = HashMap<ClipCellKey, Tile>()
    private var job: Job? = null
    private val renders = Mutex()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    private data class ClipCellKey(val renderWidth: Int, val column: Int, val row: Int)

    /**
     * Tells which part of [source]'s page the view shows, in page pixels, at [zoom]: its tiles are
     * rendered once that stays the same for a moment. A null [source], or a zoom the whole-page
     * bitmap is sharp enough for, drops them all.
     */
    fun show(source: PdfClipSource?, zoom: Float, shown: Rect) {
        synchronized(lock) {
            if (source != this.source) {
                this.source = source
                tiles = HashMap()
                wanted = null
            }
            if (source == null || zoom <= PDF_BASE_SCALE) {
                job?.cancel()
                wanted = null
                tiles = HashMap()
                return
            }
            val renderWidth = (source.pageWidth * min(zoom, PDF_MAX_CLIP_SCALE)).roundToInt()
            val next = Wanted(source, renderWidth, Rect(shown))
            if (next == wanted) return
            wanted = next
            job?.cancel()
            job = scope.launch(Dispatchers.IO) {
                delay(SETTLE_MS)
                renders.withLock { render(next) }
            }
        }
    }

    /** Drops the tiles, and any render of them, if they are [pageId]'s. */
    fun drop(pageId: String) {
        synchronized(lock) {
            if (source?.pageId != pageId) return
            job?.cancel()
            source = null
            wanted = null
            tiles = HashMap()
        }
    }

    /** Draws the tiles of [source] in [area] (page pixels) on [canvas], scaled to the page and moved by [scroll]. */
    fun draw(canvas: Canvas, source: PdfClipSource, scroll: Offset, area: Rect) {
        val drawn = synchronized(lock) {
            if (source != this.source) return
            val bounds = RectF(area)
            tiles.values.filter { RectF.intersects(it.area, bounds) }.sortedBy { it.renderWidth }
        }
        for (tile in drawn) {
            val dst = RectF(tile.area).apply { offset(-scroll.x, -scroll.y) }
            canvas.drawBitmap(tile.bitmap, null, dst, paint)
        }
    }

    private suspend fun render(wanted: Wanted) {
        val (source, renderWidth, shown) = wanted
        val cells = clipCells(shown.left, shown.top, shown.right, shown.bottom, source.pageWidth, renderWidth)
        val keys = cells.associateBy { ClipCellKey(renderWidth, it.column, it.row) }
        val missing = synchronized(lock) {
            if (this.wanted != wanted) return
            keys.filterKeys { it !in tiles }
        }.entries.toList()
        val start = System.currentTimeMillis()
        val context = currentCoroutineContext()
        val rendered = if (missing.isEmpty()) emptyList() else renderPdfClips(
            source.path, source.pageNumber, renderWidth,
            missing.map { (_, cell) -> Rect(cell.left, cell.top, cell.right, cell.bottom) },
            muPdf(),
            keepGoing = { context.isActive && synchronized(lock) { this.wanted == wanted } },
        )
        val k = source.pageWidth.toFloat() / renderWidth
        val area = synchronized(lock) {
            if (this.wanted != wanted) return
            val kept = HashMap<ClipCellKey, Tile>()
            for ((key, tile) in tiles) if (key in keys) kept[key] = tile
            missing.zip(rendered).forEach { (entry, clip) ->
                clip ?: return@forEach
                val r = clip.rect
                kept[entry.key] = Tile(renderWidth, RectF(r.left * k, r.top * k, r.right * k, r.bottom * k), clip.bitmap)
            }
            tiles = kept
            kept.values.map { it.area }.reduceOrNull { a, b -> RectF(a).apply { union(b) } }
        }
        if (rendered.isNotEmpty()) {
            log.d("Rendered ${rendered.count { it != null }} PDF tile(s) at ${renderWidth}px in ${System.currentTimeMillis() - start} ms")
        }
        area?.let { onReady(source.pageId, Rect(floor(it.left).toInt(), floor(it.top).toInt(), ceil(it.right).toInt(), ceil(it.bottom).toInt())) }
    }
}
