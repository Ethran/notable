package com.ethran.notable.data.tiles

import kotlin.math.floor

/** A rectangle of a page in page pixels: [left] and [top] inside it, [right] and [bottom] past it. */
data class TileRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top

    fun contains(x: Float, y: Float): Boolean = x >= left && x < right && y >= top && y < bottom

    fun contains(other: TileRect): Boolean =
        other.left >= left && other.top >= top && other.right <= right && other.bottom <= bottom
}

/** The box around a tile's ink, in page pixels. It can reach past the tile's [TileRect]. */
data class InkBounds(val left: Float, val top: Float, val right: Float, val bottom: Float)

/** A stroke as tiling sees it: its bounding box and what it costs in memory once loaded. */
data class TileStroke(
    val id: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val costBytes: Long,
) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
}

/**
 * How a page is tiled. A page is divided into cells of [cellWidth] x [cellHeight], the largest a
 * tile can be, and each cell into tiles holding at most [capBytes] of strokes, down to [minSide].
 * A cell is laid out on its own, so the content of one never changes the tiles of another.
 */
data class TileLimits(val capBytes: Long, val minSide: Int, val cellWidth: Int, val cellHeight: Int) {
    init {
        require(capBytes > 0 && minSide > 0 && cellWidth > 0 && cellHeight > 0) { "Invalid tile limits: $this" }
    }

    fun canSplit(rect: TileRect): Boolean = rect.width >= 2 * minSide || rect.height >= 2 * minSide
}

/** The strokes whose centre is in [rect]. */
data class TileGroup(val rect: TileRect, val strokes: List<TileStroke>)

/** The cell holding the point ([x], [y]). */
fun cellOf(x: Float, y: Float, limits: TileLimits): TileRect {
    val column = floor(x / limits.cellWidth).toInt()
    val row = floor(y / limits.cellHeight).toInt()
    return TileRect(
        column * limits.cellWidth,
        row * limits.cellHeight,
        (column + 1) * limits.cellWidth,
        (row + 1) * limits.cellHeight,
    )
}

/**
 * Lays out [strokes], whose centres are in [cell], as tiles covering the whole cell: a region over
 * the cap is cut in two where half its cost lies on each side, across its longer side, until each
 * holds at most the cap or can't be cut. A cell without strokes gets no tile.
 */
fun layoutCell(cell: TileRect, strokes: List<TileStroke>, limits: TileLimits): List<TileGroup> =
    if (strokes.isEmpty()) emptyList() else layoutRegion(cell, strokes, limits)

/** [layoutCell] for a region of a cell, which gets a tile even without strokes. */
fun layoutRegion(rect: TileRect, strokes: List<TileStroke>, limits: TileLimits): List<TileGroup> {
    if (strokes.sumOf { it.costBytes } <= limits.capBytes) return listOf(TileGroup(rect, strokes))
    val alongY = rect.height >= rect.width
    val halves = splitInHalf(rect, strokes, alongY, limits.minSide)
        ?: splitInHalf(rect, strokes, !alongY, limits.minSide)
        ?: return listOf(TileGroup(rect, strokes))
    return halves.flatMap { layoutRegion(it.rect, it.strokes, limits) }
}

private fun splitInHalf(rect: TileRect, strokes: List<TileStroke>, alongY: Boolean, minSide: Int): List<TileGroup>? {
    val start = if (alongY) rect.top else rect.left
    val end = if (alongY) rect.bottom else rect.right
    if (end - start < 2 * minSide) return null
    val center: (TileStroke) -> Float = if (alongY) TileStroke::centerY else TileStroke::centerX
    val sorted = strokes.sortedWith(compareBy(center).thenBy(TileStroke::id))
    val half = sorted.sumOf { it.costBytes } / 2.0
    var reached = 0L
    var k = 0
    while (k < sorted.lastIndex) {
        reached += sorted[k].costBytes
        if (reached >= half) break
        k++
    }
    val middle = if (k < sorted.lastIndex) (center(sorted[k]) + center(sorted[k + 1])) / 2f else center(sorted[k])
    val at = floor(middle).toInt().coerceIn(start + minSide, end - minSide)
    val (before, after) = strokes.partition { center(it) < at }
    return if (alongY) {
        listOf(TileGroup(rect.copy(bottom = at), before), TileGroup(rect.copy(top = at), after))
    } else {
        listOf(TileGroup(rect.copy(right = at), before), TileGroup(rect.copy(left = at), after))
    }
}
