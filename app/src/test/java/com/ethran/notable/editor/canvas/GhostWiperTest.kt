package com.ethran.notable.editor.canvas

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.max

class GhostWiperTest {
    /** With only three pictures, half of a ghost stays (measured on a BOOX). */
    @Test
    fun theLinesMakeEveryRowBlackForFivePicturesInARow() {
        val height = 2_480
        val now = IntArray(height)
        val longest = IntArray(height)
        for (step in 1..WIPE_STEPS) {
            val black = lineTops(step, height).flatMapTo(mutableSetOf()) { it until it + LINE_PX }
            for (row in 0 until height) {
                now[row] = if (row in black) now[row] + 1 else 0
                longest[row] = max(longest[row], now[row])
            }
        }
        assertEquals(5, longest.min())
    }
}
