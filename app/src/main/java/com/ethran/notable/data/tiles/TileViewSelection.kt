package com.ethran.notable.data.tiles

/**
 * Zoom at or below which ¼-scale tile previews ([com.ethran.notable.io.TILE_PREVIEW_SCALE]) are
 * already pixel-sharp on screen, so no non-dirty stroke tiles load (overview mode).
 */
internal const val OVERVIEW_ZOOM = 0.25f

/** Maximum summed memory cost of non-dirty stroke tiles loaded for a viewport. */
internal const val MAX_VIEW_TILE_BYTES = 32L * 1024 * 1024

/** Maximum summed memory cost of non-dirty stroke tiles kept resident while panning. */
internal const val MAX_KEPT_TILE_BYTES = 64L * 1024 * 1024

internal fun InkBounds.intersects(rect: TileRect): Boolean =
    left < rect.right && right > rect.left && top < rect.bottom && bottom > rect.top

/**
 * Area around [shown] whose tiles are wanted: half a view left/right and a view above/below,
 * bounded to one physical screen (`maxScreenWidth` x `maxScreenHeight`) so zooming out does not
 * explode the prefetch margin.
 */
internal fun wantedBounds(shown: TileRect, maxScreenWidth: Int, maxScreenHeight: Int): TileRect {
    val padX = (shown.width / 2).let { if (maxScreenWidth > 0) minOf(it, maxScreenWidth / 2) else it }
    val padY = shown.height.let { if (maxScreenHeight > 0) minOf(it, maxScreenHeight) else it }
    return TileRect(shown.left - padX, shown.top - padY, shown.right + padX, shown.bottom + padY)
}

/**
 * Area around [shown] whose tiles stay loaded: a view left/right and three views above/below,
 * bounded by physical screen dimensions so zooming out does not keep an unbounded region resident.
 */
internal fun keptBounds(shown: TileRect, maxScreenWidth: Int, maxScreenHeight: Int): TileRect {
    val padX = shown.width.let { if (maxScreenWidth > 0) minOf(it, maxScreenWidth) else it }
    val padY = (3 * shown.height).let { if (maxScreenHeight > 0) minOf(it, 3 * maxScreenHeight) else it }
    return TileRect(shown.left - padX, shown.top - padY, shown.right + padX, shown.bottom + padY)
}

/**
 * Picks the tiles to load for [shown] at [zoom]: always [dirty] tiles (which have no preview),
 * plus non-dirty tiles intersecting [wanted], prioritized on-screen and closest to the centre of
 * [shown], up to [maxBytes]. At or below [OVERVIEW_ZOOM], only [dirty] tiles are picked so
 * zoomed-out views render from previews.
 */
internal fun pickViewTiles(
    tiles: List<PlacedTile>,
    shown: TileRect,
    wanted: TileRect,
    zoom: Float,
    dirty: Set<String> = emptySet(),
    maxBytes: Long = MAX_VIEW_TILE_BYTES,
): Set<String> {
    val picked = LinkedHashSet<String>()
    for (tile in tiles) if (tile.id in dirty) picked += tile.id
    if (zoom <= OVERVIEW_ZOOM) return picked

    val candidates = tiles
        .filter { it.id !in dirty && it.inkBounds?.intersects(wanted) == true }
        .sortedWith(closestToShownComparator(shown))

    var bytes = 0L
    for (tile in candidates) {
        if (bytes > 0L && bytes + tile.costBytes > maxBytes) break
        bytes += tile.costBytes
        picked += tile.id
    }
    return picked
}

/**
 * Picks which [loaded] tiles to drop for [shown] at [zoom]. Never drops [dirty] tiles. At or below
 * [OVERVIEW_ZOOM] drops every non-dirty tile; otherwise drops tiles outside [kept] and, if the
 * remaining non-dirty tiles still exceed [maxKeptBytes], drops those farthest from [shown].
 */
internal fun tilesToDrop(
    tiles: List<PlacedTile>,
    loaded: Set<String>,
    dirty: Set<String>,
    shown: TileRect,
    kept: TileRect,
    zoom: Float,
    maxKeptBytes: Long = MAX_KEPT_TILE_BYTES,
): Set<String> {
    val dropped = HashSet<String>()
    val remaining = ArrayList<PlacedTile>()
    for (tile in tiles) {
        if (tile.id !in loaded || tile.id in dirty) continue
        if (zoom <= OVERVIEW_ZOOM || tile.inkBounds?.intersects(kept) != true) {
            dropped += tile.id
        } else {
            remaining += tile
        }
    }
    if (remaining.sumOf { it.costBytes } <= maxKeptBytes) return dropped

    val ranked = remaining.sortedWith(closestToShownComparator(shown))
    var keptBytes = 0L
    for (tile in ranked) {
        if (keptBytes > 0L && keptBytes + tile.costBytes > maxKeptBytes) {
            dropped += tile.id
        } else {
            keptBytes += tile.costBytes
        }
    }
    return dropped
}

private fun closestToShownComparator(shown: TileRect): Comparator<PlacedTile> {
    val cx = (shown.left + shown.right) / 2.0
    val cy = (shown.top + shown.bottom) / 2.0
    return compareBy<PlacedTile> { it.inkBounds?.intersects(shown) != true }
        .thenBy { tile ->
            val dx = (tile.rect.left + tile.rect.right) / 2.0 - cx
            val dy = (tile.rect.top + tile.rect.bottom) / 2.0 - cy
            dx * dx + dy * dy
        }
}
