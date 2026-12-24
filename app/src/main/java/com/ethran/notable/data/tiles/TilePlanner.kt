package com.ethran.notable.data.tiles

import java.util.UUID

/** A tile with its strokes' summed [costBytes], their number and their [inkBounds]; null without strokes. */
data class PlacedTile(
    val id: String,
    val rect: TileRect,
    val costBytes: Long,
    val strokeCount: Int,
    val inkBounds: InkBounds?,
)

/**
 * What the optimization pass changes on a page: tiles to write, tiles to delete, and the tile each
 * moved or new stroke now belongs to, by stroke id.
 */
data class TilePlan(
    val upserts: List<PlacedTile>,
    val deletions: List<String>,
    val assignments: Map<String, String>,
) {
    val isEmpty: Boolean get() = upserts.isEmpty() && deletions.isEmpty() && assignments.isEmpty()
}

/**
 * Plans the tiles of a page holding [strokes], tiled as [stored] with [assigned] (stroke id to tile
 * id). Each stroke belongs to the tile holding its centre, and the tiles of a cell cover all of it.
 *
 * Tiles change only where they no longer fit the content. A tile over the cap is split on its own
 * ([layoutCell] within it), and two tiles that make a rectangle together are merged while they hold
 * at most half the cap, so a tile doesn't flip between one and two. A cell is laid out afresh only
 * when its tiles don't cover it exactly (it has none yet, or the sheet changed size), when a stroke
 * is in none of them, or when it holds so little
 * that one tile would do. A tile laid out where a stored one was keeps its id while it holds the
 * same strokes, which none were saved again since they were tiled; otherwise it gets a new id. So
 * what is derived from a tile's strokes, such as its preview, is valid for as long as its id.
 */
fun planTiles(
    strokes: List<TileStroke>,
    assigned: Map<String, String>,
    stored: List<PlacedTile>,
    limits: TileLimits,
    newId: () -> String = { UUID.randomUUID().toString() },
): TilePlan {
    val upserts = ArrayList<PlacedTile>()
    val deletions = ArrayList<String>()
    val assignments = LinkedHashMap<String, String>()

    val strokesByCell = strokes.groupBy { cellOf(it.centerX, it.centerY, limits) }
    val tilesByCell = HashMap<TileRect, MutableList<PlacedTile>>()
    for (tile in stored) {
        val cell = cellOf(tile.rect.left.toFloat(), tile.rect.top.toFloat(), limits)
        if (cell.contains(tile.rect)) tilesByCell.getOrPut(cell) { ArrayList() } += tile
        else deletions += tile.id
    }

    val cells = (strokesByCell.keys + tilesByCell.keys).sortedWith(compareBy(TileRect::top, TileRect::left))
    for (cell in cells) {
        val inCell = strokesByCell[cell].orEmpty()
        val tiles = tilesByCell[cell].orEmpty()
        val storedById = tiles.associateBy { it.id }
        val storedByRect = tiles.associateBy { it.rect }
        val kept = HashSet<String>()
        for (slot in merged(slotsOf(cell, inCell, tiles, limits), limits.capBytes / 2)) {
            val reused = slot.id?.takeIf { it !in kept } ?: storedByRect[slot.group.rect]?.id?.takeIf { it !in kept }
            val id = reused?.takeIf { holdsExactly(storedById[it], slot.group.strokes, assigned) } ?: newId()
            kept += id
            val placed = placedTile(id, slot.group)
            if (placed != storedById[id]) upserts += placed
            for (stroke in slot.group.strokes) if (assigned[stroke.id] != id) assignments[stroke.id] = id
        }
        tiles.forEach { if (it.id !in kept) deletions += it.id }
    }
    return TilePlan(upserts, deletions, assignments)
}

private fun holdsExactly(tile: PlacedTile?, strokes: List<TileStroke>, assigned: Map<String, String>): Boolean =
    tile != null && tile.strokeCount == strokes.size && strokes.all { assigned[it.id] == tile.id }

/** A tile to be: the id of the stored tile it continues, if any, and its rectangle and strokes. */
private class Slot(val id: String?, val group: TileGroup) {
    val costBytes: Long = group.strokes.sumOf { it.costBytes }
}

private fun slotsOf(cell: TileRect, strokes: List<TileStroke>, tiles: List<PlacedTile>, limits: TileLimits): List<Slot> {
    if (strokes.isEmpty()) return emptyList()
    val fresh = { layoutCell(cell, strokes, limits).map { Slot(null, it) } }
    if (tiles.sumOf { it.rect.width.toLong() * it.rect.height } != cell.width.toLong() * cell.height) return fresh()
    val members = tiles.associateWith { ArrayList<TileStroke>() }
    for (stroke in strokes) {
        val tile = tiles.firstOrNull { it.rect.contains(stroke.centerX, stroke.centerY) } ?: return fresh()
        members.getValue(tile) += stroke
    }
    if (tiles.size > 1 && strokes.sumOf { it.costBytes } <= limits.capBytes / 2) return fresh()
    return members.flatMap { (tile, inside) ->
        val overCap = inside.sumOf { it.costBytes } > limits.capBytes && limits.canSplit(tile.rect)
        if (overCap) layoutRegion(tile.rect, inside, limits).map { Slot(null, it) }
        else listOf(Slot(tile.id, TileGroup(tile.rect, inside)))
    }
}

/** [slots] with every two that make a rectangle together and hold at most [limit] merged, keeping the larger one's id. */
private fun merged(slots: List<Slot>, limit: Long): List<Slot> {
    val result = slots.toMutableList()
    var mergedAny = true
    while (mergedAny) {
        mergedAny = false
        search@ for (i in result.indices) for (j in i + 1 until result.size) {
            val a = result[i]
            val b = result[j]
            if (a.costBytes + b.costBytes > limit) continue
            val union = unionRect(a.group.rect, b.group.rect) ?: continue
            val larger = if (b.costBytes > a.costBytes) b else a
            result[i] = Slot(larger.id, TileGroup(union, a.group.strokes + b.group.strokes))
            result.removeAt(j)
            mergedAny = true
            break@search
        }
    }
    return result
}

/** The rectangle [a] and [b] make together, if they share a whole side; null otherwise. */
private fun unionRect(a: TileRect, b: TileRect): TileRect? = when {
    a.top == b.top && a.bottom == b.bottom && (a.right == b.left || b.right == a.left) ->
        TileRect(minOf(a.left, b.left), a.top, maxOf(a.right, b.right), a.bottom)
    a.left == b.left && a.right == b.right && (a.bottom == b.top || b.bottom == a.top) ->
        TileRect(a.left, minOf(a.top, b.top), a.right, maxOf(a.bottom, b.bottom))
    else -> null
}

private fun placedTile(id: String, group: TileGroup): PlacedTile {
    val strokes = group.strokes
    return PlacedTile(
        id = id,
        rect = group.rect,
        costBytes = strokes.sumOf { it.costBytes },
        strokeCount = strokes.size,
        inkBounds = if (strokes.isEmpty()) null else InkBounds(
            strokes.minOf { it.left },
            strokes.minOf { it.top },
            strokes.maxOf { it.right },
            strokes.maxOf { it.bottom },
        ),
    )
}
