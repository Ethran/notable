package com.ethran.notable.data.tiles

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TileViewSelectionTest {

    private fun sheetTile(sheet: Int, costBytes: Long = 1024L * 1024L): PlacedTile {
        val top = sheet * 1400
        return PlacedTile(
            id = "tile-$sheet",
            rect = TileRect(0, top, 1000, top + 1400),
            costBytes = costBytes,
            strokeCount = 20,
            inkBounds = InkBounds(50f, top + 50f, 950f, top + 1350f),
        )
    }

    @Test
    fun `zoomed out to overview picks only dirty tiles and drops non-dirty ones`() {
        val tiles = (0 until 10).map { sheetTile(it) }
        val shown = TileRect(0, 0, 4000, 14000)
        val wanted = wantedBounds(shown, maxScreenWidth = 1000, maxScreenHeight = 1400)
        val kept = keptBounds(shown, maxScreenWidth = 1000, maxScreenHeight = 1400)

        val picked = pickViewTiles(tiles, shown, wanted, zoom = OVERVIEW_ZOOM, dirty = setOf("tile-3"))
        assertEquals(setOf("tile-3"), picked)

        val dropped = tilesToDrop(
            tiles = tiles,
            loaded = setOf("tile-0", "tile-1", "tile-3"),
            dirty = setOf("tile-3"),
            shown = shown,
            kept = kept,
            zoom = OVERVIEW_ZOOM,
        )
        assertEquals(setOf("tile-0", "tile-1"), dropped)
    }

    @Test
    fun `wanted and kept margins stay bounded by screen size when zoomed out`() {
        val zoomedOut = TileRect(0, 0, 4000, 5600)
        assertEquals(TileRect(-500, -1400, 4500, 7000), wantedBounds(zoomedOut, maxScreenWidth = 1000, maxScreenHeight = 1400))
        assertEquals(TileRect(-1000, -4200, 5000, 9800), keptBounds(zoomedOut, maxScreenWidth = 1000, maxScreenHeight = 1400))
    }

    @Test
    fun `byte cap prioritizes on-screen tiles closest to view center`() {
        val tiles = (0 until 10).map { sheetTile(it, costBytes = 2L * 1024 * 1024) }
        // View spans sheets 2..7 (center around sheet 4/5) at 0.5x zoom, cap allows 3 tiles (6 MiB).
        val shown = TileRect(0, 2800, 1000, 11200)
        val wanted = wantedBounds(shown, maxScreenWidth = 1000, maxScreenHeight = 1400)

        val picked = pickViewTiles(tiles, shown, wanted, zoom = 0.5f, maxBytes = 6L * 1024 * 1024)

        assertEquals(3, picked.size)
        assertTrue("tile-4" in picked && "tile-5" in picked)
    }

    @Test
    fun `tilesToDrop trims excess resident tiles farthest from shown while preserving dirty`() {
        val tiles = (0 until 6).map { sheetTile(it, costBytes = 2L * 1024 * 1024) }
        val shown = TileRect(0, 2 * 1400, 1000, 3 * 1400)
        val kept = TileRect(0, 0, 1000, 6 * 1400)

        val dropped = tilesToDrop(
            tiles = tiles,
            loaded = tiles.map { it.id }.toSet(),
            dirty = setOf("tile-0"),
            shown = shown,
            kept = kept,
            zoom = 1f,
            maxKeptBytes = 4L * 1024 * 1024, // keeps 2 non-dirty tiles: sheet 2 (on-screen) + closest neighbor
        )

        assertTrue("tile-0" !in dropped) // dirty never dropped
        assertTrue("tile-2" !in dropped) // on-screen kept
        assertEquals(3, dropped.size) // 5 non-dirty minus 2 kept = 3 dropped
    }

    @Test
    fun `fast downward scroll projects preview lookahead forward without prefetching behind`() {
        val shown = TileRect(0, 4 * 1400, 1000, 5 * 1400)
        // 10 px/ms downward -> 3000 px ahead (~2.14 screens), clamped within [1400, 4200].
        val lookahead = previewLookaheadBounds(
            shown = shown,
            velocityX = 0f,
            velocityY = 10f,
            zoom = 1f,
            maxScreenWidth = 1000,
            maxScreenHeight = 1400,
        )!!
        assertEquals(shown.top, lookahead.top)
        assertEquals(shown.bottom + 3000, lookahead.bottom)
    }

    @Test
    fun `upward scroll and overview zoom bound preview lookahead appropriately`() {
        val shown = TileRect(0, 5 * 1400, 1000, 6 * 1400)
        val up = previewLookaheadBounds(shown, velocityX = 0f, velocityY = -30f, zoom = 1f, maxScreenWidth = 1000, maxScreenHeight = 1400)!!
        assertEquals(shown.top - 3 * 1400, up.top) // clamped at 3 screens ahead
        assertEquals(shown.bottom, up.bottom) // nothing behind

        val overview = previewLookaheadBounds(shown, velocityX = 0f, velocityY = 10f, zoom = OVERVIEW_ZOOM, maxScreenWidth = 1000, maxScreenHeight = 1400)
        assertEquals(null, overview)
    }

    @Test
    fun `pickPreviewPlan puts visible tiles first and upcoming tiles nearest to shown`() {
        val tiles = (0 until 10).map { sheetTile(it) }
        val shown = TileRect(0, 3 * 1400, 1000, 4 * 1400)
        val lookahead = TileRect(0, 3 * 1400, 1000, 7 * 1400)

        val plan = pickPreviewPlan(tiles, shown, lookahead, maxLookahead = 2)

        assertEquals(listOf("tile-3"), plan.visible.map { it.id })
        assertEquals(listOf("tile-4", "tile-5"), plan.lookahead.map { it.id })
    }
}
