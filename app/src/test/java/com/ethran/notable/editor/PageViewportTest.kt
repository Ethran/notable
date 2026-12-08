package com.ethran.notable.editor

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import org.junit.Assert.assertEquals
import org.junit.Test

class PageViewportTest {

    private val anywhere: (PageViewport) -> PageViewport = { it }
    private val notAboveTheTop: (PageViewport) -> PageViewport =
        { it.copy(scroll = Offset(it.scroll.x, it.scroll.y.coerceAtLeast(0f))) }

    @Test
    fun aShift_movesTheViewByExactlyTheWholePixelsTheScreenMoves() {
        val start = PageViewport(Offset(0f, 15180.3f), 0.9845177f)
        val shift = start.wholePixelShiftTo(start.copy(scroll = Offset(0f, 15204.5f)), Offset.Zero, anywhere)
        assertEquals(IntOffset(0, 24), shift.movement)
        assertEquals(24f, (shift.viewport.scroll.y - start.scroll.y) * start.zoom, 0.01f)
        assertEquals(24.2f * start.zoom - 24f, shift.remainder.y, 0.01f)
    }

    @Test
    fun movesUnderAPixel_addUp() {
        val start = PageViewport(Offset(0f, 100f), 0.98f)
        var viewport = start
        var remainder = Offset.Zero
        var moved = 0
        repeat(10) {
            val target = viewport.copy(scroll = viewport.scroll + Offset(0f, 0.3f / viewport.zoom))
            val shift = viewport.wholePixelShiftTo(target, remainder, anywhere)
            moved += shift.movement.y
            viewport = shift.viewport
            remainder = shift.remainder
        }
        assertEquals(3, moved)
        assertEquals(3f, (viewport.scroll.y - start.scroll.y) * start.zoom, 0.01f)
    }

    @Test
    fun aMoveRoundedPastTheEdge_stopsTheWholePixelsShortOfIt() {
        val start = PageViewport(Offset(0f, 2.6f), 1f)
        val shift = start.wholePixelShiftTo(start.copy(scroll = Offset(0f, -10f)), Offset.Zero, notAboveTheTop)
        assertEquals(IntOffset(0, -2), shift.movement)
        assertEquals(0.6f, shift.viewport.scroll.y, 0.001f)
        assertEquals(Offset.Zero, shift.remainder)
    }
}
