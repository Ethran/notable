package com.ethran.notable.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfClipCellsTest {

    @Test
    fun `the cells cover what is shown, at the render's scale`() {
        val cells = clipCells(left = 300, top = 1000, right = 700, bottom = 1500, pageWidth = 1000, renderWidth = 2000)

        assertTrue(cells.minOf { it.left } <= 600 && cells.maxOf { it.right } >= 1400)
        assertTrue(cells.minOf { it.top } <= 2000 && cells.maxOf { it.bottom } >= 3000)
        assertEquals(cells.size, cells.map { it.column to it.row }.toSet().size)
        cells.forEach { assertEquals(it.left, it.column * PDF_CLIP_TILE) }
    }

    @Test
    fun `no cell reaches past the page's right edge`() {
        val cells = clipCells(left = 800, top = 0, right = 1300, bottom = 400, pageWidth = 1000, renderWidth = 2000)

        assertEquals(2000, cells.maxOf { it.right })
        assertEquals(setOf(3), cells.map { it.column }.toSet())
        assertTrue(clipCells(left = 1100, top = 0, right = 1300, bottom = 400, pageWidth = 1000, renderWidth = 2000).isEmpty())
    }
}
