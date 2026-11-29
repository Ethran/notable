package com.ethran.notable.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PageFormatTest {

    // A Note Air 5C's xdpi.
    private val noteAir = 304.8f

    @Test
    fun `a preset is its paper at real size, upright`() {
        assertEquals(SheetSize(2519, 3564), PageFormat.A4.sheetSize(noteAir))
        assertEquals(SheetSize(1778, 2519), PageFormat.A5.sheetSize(noteAir))
        assertEquals(SheetSize(3564, 5042), PageFormat.A3.sheetSize(noteAir))
        assertEquals(SheetSize(1262, 1778), PageFormat.A6.sheetSize(noteAir))
        assertEquals(SheetSize(2591, 3353), PageFormat.LETTER.sheetSize(noteAir))
    }

    @Test
    fun `the A sizes halve one into the next`() {
        val a4 = PageFormat.A4.sheetSize(noteAir)!!
        val a5 = PageFormat.A5.sheetSize(noteAir)!!
        assertEquals(a4.width, a5.height)
        assertEquals(a4.height / 2f, a5.width.toFloat(), 5f)
    }

    @Test
    fun `a denser screen makes the same paper of more pixels`() {
        assertEquals(SheetSize(1868, 2643), PageFormat.A4.sheetSize(226f))
    }

    @Test
    fun `an infinite page has no sheet`() {
        assertNull(PageFormat.INFINITE.sheetSize(noteAir))
    }

    @Test
    fun `every preset is recognised from the sheet it makes on the same screen`() {
        for (format in PageFormat.entries.filter { it != PageFormat.INFINITE }) {
            assertEquals("$format", format, PageFormat.matching(format.sheetSize(noteAir)!!, noteAir))
        }
    }

    @Test
    fun `a sheet not at a preset's real size matches none`() {
        assertNull("made on another screen", PageFormat.matching(PageFormat.A4.sheetSize(226f)!!, noteAir))
        assertNull("of A4's proportions, smaller", PageFormat.matching(SheetSize(1860, 2632), noteAir))
        assertNull(PageFormat.matching(SheetSize(1000, 1000), noteAir))
    }
}
