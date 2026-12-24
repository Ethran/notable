package com.ethran.notable.data.tiles

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TilePlannerTest {

    private companion object {
        var nextId = 0
    }

    private val kb = 1000L
    private val limits = TileLimits(capBytes = 2_000 * kb, minSide = 232, cellWidth = 1860, cellHeight = 2632)
    private val strokeCost = 6 * kb

    private class TiledPage(val limits: TileLimits) {
        val strokes = LinkedHashMap<String, TileStroke>()
        val tiles = LinkedHashMap<String, PlacedTile>()
        val assigned = HashMap<String, String>()
        fun plan(): TilePlan = planTiles(strokes.values.toList(), assigned, tiles.values.toList(), limits) { "t${nextId++}" }

        fun optimize(): TilePlan = plan().also { apply(it) }

        fun apply(plan: TilePlan) {
            plan.deletions.forEach { id ->
                tiles.remove(id)
                assigned.values.removeAll { it == id }
            }
            plan.upserts.forEach { tiles[it.id] = it }
            assigned.putAll(plan.assignments)
        }

        fun add(stroke: TileStroke) {
            strokes[stroke.id] = stroke
        }

        fun remove(id: String) {
            strokes.remove(id)
            assigned.remove(id)
        }

        fun tileAt(x: Float, y: Float): PlacedTile = tiles.values.single { it.rect.contains(x, y) }

        fun members(tileId: String): List<TileStroke> = strokes.values.filter { assigned[it.id] == tileId }
    }

    private fun stroke(id: String, x: Float, y: Float, halfWidth: Float = 10f, halfHeight: Float = 10f) =
        TileStroke(id, x - halfWidth, y - halfHeight, x + halfWidth, y + halfHeight, strokeCost)

    /** 2,400 strokes, 14.4 MB, spread over the first sheet. */
    private fun TiledPage.addLecture() {
        for (row in 0 until 60) for (column in 0 until 40)
            add(stroke("lecture-$row-$column", 15 + column * 46.5f, 15 + row * 43.6f))
    }

    /** 120 strokes, 720 kB, in the middle of the second sheet. */
    private fun TiledPage.addDiagram() {
        for (row in 0 until 12) for (column in 0 until 10)
            add(stroke("diagram-$row-$column", 600 + column * 60f, 3000 + row * 50f))
    }

    private fun assertConsistent(page: TiledPage) {
        val byCell = page.tiles.values.groupBy { cellOf(it.rect.left.toFloat(), it.rect.top.toFloat(), page.limits) }
        for ((cell, tiles) in byCell) {
            tiles.forEach { assertTrue("${it.rect} outside $cell", cell.contains(it.rect)) }
            val area = tiles.sumOf { it.rect.width.toLong() * it.rect.height }
            assertEquals("tiles of $cell don't cover it exactly", cell.width.toLong() * cell.height, area)
            for (i in tiles.indices) for (j in i + 1 until tiles.size) {
                val a = tiles[i].rect
                val b = tiles[j].rect
                val overlap = a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom
                assertFalse("$a overlaps $b", overlap)
            }
        }
        for (stroke in page.strokes.values) {
            val tile = page.tiles[page.assigned[stroke.id]]
            assertNotNull("${stroke.id} has no tile", tile)
            assertTrue("${stroke.id} is outside its tile", tile!!.rect.contains(stroke.centerX, stroke.centerY))
        }
        for (tile in page.tiles.values) {
            val members = page.members(tile.id)
            assertEquals(members.size, tile.strokeCount)
            assertEquals(members.sumOf { it.costBytes }, tile.costBytes)
        }
    }

    private fun laidOutExampleA(): TiledPage = TiledPage(limits).apply {
        addLecture()
        addDiagram()
        optimize()
    }

    @Test
    fun `a dense sheet gets small tiles, a sparse one a single tile, an empty one none`() {
        val page = laidOutExampleA()
        assertConsistent(page)

        val lecture = page.tiles.values.filter { it.rect.top < limits.cellHeight }
        assertEquals(8, lecture.size)
        lecture.forEach {
            assertTrue("${it.costBytes} over the cap", it.costBytes <= limits.capBytes)
            assertTrue("${it.rect} is not about an eighth of the sheet", it.rect.width in 880..980 && it.rect.height in 600..700)
        }

        val diagram = page.tiles.values.filter { it.rect.top >= limits.cellHeight }
        assertEquals(listOf(TileRect(0, 2632, 1860, 5264)), diagram.map { it.rect })
        assertEquals(120, diagram.single().strokeCount)
        assertTrue(page.tiles.values.none { it.rect.top >= 2 * limits.cellHeight })
    }

    @Test
    fun `a page laid out again without changes changes nothing`() {
        val page = laidOutExampleA()
        assertTrue(page.plan().isEmpty)
    }

    @Test
    fun `a tile written over the cap is split on its own`() {
        val page = laidOutExampleA()
        val before = page.tiles.toMap()
        val crowded = page.tileAt(100f, 100f)
        for (row in 0 until 20) for (column in 0 until 20)
            page.add(stroke("more-$row-$column", 50 + column * 37f, 50 + row * 27f))

        val plan = page.optimize()
        assertConsistent(page)

        assertEquals(listOf(crowded.id), plan.deletions)
        val untouched = before.keys - crowded.id
        assertTrue(plan.upserts.none { it.id in untouched })
        untouched.forEach { assertEquals(before[it], page.tiles[it]) }

        val pieces = page.tiles.values.filter { it.id !in before }
        assertTrue(pieces.size >= 2)
        pieces.forEach {
            assertTrue("${it.rect} outside ${crowded.rect}", crowded.rect.contains(it.rect))
            assertTrue(it.costBytes <= limits.capBytes || !limits.canSplit(it.rect))
        }
        assertTrue(page.plan().isEmpty)
    }

    @Test
    fun `two neighbouring tiles left with little ink are merged`() {
        val page = laidOutExampleA()
        val upper = page.tileAt(100f, 100f)
        val lower = page.tileAt(100f, 1000f)
        assertEquals(upper.rect.bottom, lower.rect.top)
        for (tile in listOf(upper, lower)) page.members(tile.id).drop(40).forEach { page.remove(it.id) }

        val plan = page.optimize()
        assertConsistent(page)

        assertEquals(setOf(upper.id, lower.id), plan.deletions.toSet())
        val merged = page.tileAt(100f, 100f)
        assertEquals(TileRect(upper.rect.left, upper.rect.top, upper.rect.right, lower.rect.bottom), merged.rect)
        assertEquals(80, merged.strokeCount)
        assertEquals(7, page.tiles.values.count { it.rect.top < limits.cellHeight })
        assertTrue(page.plan().isEmpty)
    }

    @Test
    fun `a stroke belongs to the tile of its centre and widens that tile's ink`() {
        val page = laidOutExampleA()
        val arrow = TileStroke("arrow", 400f, 100f, 420f, 2000f, strokeCost)
        page.add(arrow)
        page.optimize()
        assertConsistent(page)

        val tile = page.tiles.getValue(page.assigned.getValue("arrow"))
        assertTrue(tile.rect.contains(410f, 1050f))
        val ink = tile.inkBounds!!
        assertEquals(100f, ink.top)
        assertEquals(2000f, ink.bottom)
    }

    @Test
    fun `a tile whose stroke was saved again gets a new id, its neighbours keep theirs`() {
        val page = laidOutExampleA()
        val before = page.tiles.toMap()
        val edited = page.tileAt(100f, 100f)
        page.assigned.remove(page.members(edited.id).first().id)

        val plan = page.optimize()
        assertConsistent(page)

        assertEquals(listOf(edited.id), plan.deletions)
        val replacement = page.tileAt(100f, 100f)
        assertEquals(edited.copy(id = replacement.id), replacement)
        (before.keys - edited.id).forEach { assertEquals(before[it], page.tiles[it]) }
    }

    @Test
    fun `writing below the last sheet tiles only the new sheet`() {
        val page = laidOutExampleA()
        val before = page.tiles.toMap()
        page.add(stroke("below", 300f, 6000f))

        val plan = page.optimize()
        assertConsistent(page)

        assertTrue(plan.deletions.isEmpty())
        assertEquals(listOf(TileRect(0, 5264, 1860, 7896)), plan.upserts.map { it.rect })
        before.forEach { (id, tile) -> assertEquals(tile, page.tiles[id]) }
    }

    @Test
    fun `a sheet whose ink is all erased loses its tiles`() {
        val page = laidOutExampleA()
        page.strokes.keys.filter { it.startsWith("diagram") }.forEach { page.remove(it) }

        val plan = page.optimize()
        assertConsistent(page)

        assertEquals(1, plan.deletions.size)
        assertTrue(page.tiles.values.none { it.rect.top >= limits.cellHeight })
    }

    @Test
    fun `tiles across a new sheet size are laid out again`() {
        val page = laidOutExampleA()
        val taller = TiledPage(limits.copy(cellHeight = 3000))
        page.strokes.values.forEach(taller::add)
        page.tiles.values.forEach { taller.tiles[it.id] = it }
        taller.assigned.putAll(page.assigned)

        taller.optimize()
        assertConsistent(taller)
        assertTrue(taller.plan().isEmpty)
    }

    @Test
    fun `ink too dense to split stays in one tile over the cap`() {
        val page = TiledPage(limits)
        for (i in 0 until 500) page.add(stroke("dot-$i", 100f, 100f, 1f, 1f))
        page.optimize()
        assertConsistent(page)

        val dense = page.tileAt(100f, 100f)
        assertEquals(500, dense.strokeCount)
        assertFalse(limits.canSplit(dense.rect))
        assertTrue(page.plan().isEmpty)
    }
}
