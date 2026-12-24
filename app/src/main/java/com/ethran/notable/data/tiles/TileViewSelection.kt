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

/** How far ahead (ms of current scroll velocity) to prefetch tile previews while scrolling. */
internal const val PREVIEW_LOOKAHEAD_MS = 300f

/** Gap (ms) after which prior scroll position is treated as settled rather than continuous motion. */
internal const val SCROLL_VELOCITY_RESET_MS = 400L

/** Maximum number of look-ahead previews queued behind visible tiles per viewport update. */
internal const val MAX_LOOKAHEAD_PREVIEWS = 18

private const val LOOKAHEAD_MOVE_FRACTION = 0.15f

/** Preview work split into tiles currently on screen and upcoming tiles in the scroll direction. */
internal data class PreviewPlan(
    val visible: List<PlacedTile>,
    val lookahead: List<PlacedTile>,
)

/**
 * Area ahead of [shown] to prefetch tile previews for, given scroll velocity ([velocityX],
 * [velocityY]) in page pixels per millisecond.
 *
 * - At or below [OVERVIEW_ZOOM], returns null so workers and the preview cache focus exclusively
 *   on tiles currently visible on screen.
 * - When stationary (predicted travel below 15% of the viewport on both axes), falls back to
 *   [wantedBounds] so adjacent screens stay warm.
 * - When moving, projects forward by [PREVIEW_LOOKAHEAD_MS] in the direction of travel, clamped
 *   between one screen and 2× width / 3× height ahead, without prefetching behind.
 */
internal fun previewLookaheadBounds(
    shown: TileRect,
    velocityX: Float,
    velocityY: Float,
    zoom: Float,
    maxScreenWidth: Int,
    maxScreenHeight: Int,
): TileRect? {
    if (zoom <= OVERVIEW_ZOOM) return null
    val rawLeadX = velocityX * PREVIEW_LOOKAHEAD_MS
    val rawLeadY = velocityY * PREVIEW_LOOKAHEAD_MS
    val movingX = kotlin.math.abs(rawLeadX) >= shown.width * LOOKAHEAD_MOVE_FRACTION
    val movingY = kotlin.math.abs(rawLeadY) >= shown.height * LOOKAHEAD_MOVE_FRACTION
    if (!movingX && !movingY) return wantedBounds(shown, maxScreenWidth, maxScreenHeight)

    val unitW = if (maxScreenWidth > 0) minOf(shown.width, maxScreenWidth) else shown.width
    val unitH = if (maxScreenHeight > 0) minOf(shown.height, maxScreenHeight) else shown.height
    val leadX = directionalLead(rawLeadX, movingX, unitW, 2 * unitW)
    val leadY = directionalLead(rawLeadY, movingY, unitH, 3 * unitH)
    val padX = if (movingX) 0 else unitW / 2
    val padY = if (movingY) 0 else unitH / 2
    return TileRect(
        left = shown.left + minOf(0, leadX) - padX,
        top = shown.top + minOf(0, leadY) - padY,
        right = shown.right + maxOf(0, leadX) + padX,
        bottom = shown.bottom + maxOf(0, leadY) + padY,
    )
}

private fun directionalLead(rawLead: Float, moving: Boolean, minLead: Int, maxLead: Int): Int {
    if (!moving) return 0
    val mag = kotlin.math.abs(rawLead).toInt().coerceIn(minLead, maxLead)
    return if (rawLead > 0f) mag else -mag
}

/**
 * Splits [previewable] tiles into those currently intersecting [shown] (closest to viewport centre
 * first) and upcoming tiles in [lookahead] (closest to [shown] first, capped at [maxLookahead]).
 */
internal fun pickPreviewPlan(
    previewable: List<PlacedTile>,
    shown: TileRect,
    lookahead: TileRect?,
    maxLookahead: Int = MAX_LOOKAHEAD_PREVIEWS,
): PreviewPlan {
    val comparator = closestToShownComparator(shown)
    val visible = previewable
        .filter { it.inkBounds?.intersects(shown) == true }
        .sortedWith(comparator)
    if (lookahead == null || maxLookahead <= 0) return PreviewPlan(visible, emptyList())
    val visibleIds = visible.mapTo(HashSet()) { it.id }
    val upcoming = previewable
        .filter { it.id !in visibleIds && it.inkBounds?.intersects(lookahead) == true }
        .sortedWith(comparator)
        .take(maxLookahead)
    return PreviewPlan(visible, upcoming)
}

/**
 * Non-dirty tiles with ink ordered nearest to [shown] first, for warming the whole-page 1/8×
 * scrub preview cache when a page opens. Includes currently loaded tiles so scrubbing away and
 * back has instant previews too.
 */
internal fun warmPreviewOrder(
    tiles: List<PlacedTile>,
    dirty: Set<String>,
    shown: TileRect,
): List<PlacedTile> = tiles
    .filter { it.inkBounds != null && it.id !in dirty }
    .sortedWith(closestToShownComparator(shown))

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
