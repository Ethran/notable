package com.ethran.notable.editor.utils

import com.ethran.notable.editor.ui.toolbar.model.ToolbarPen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbnailPaletteTest {
    private val colour = nearestColours(COLOUR_PALETTE, byLightness = false)
    private val grey = nearestColours(GREY_PALETTE, byLightness = true)

    private fun reduced(table: ByteArray, argb: Int): Int {
        val palette = if (table === colour) COLOUR_PALETTE else GREY_PALETTE
        return palette[table[colourIndex(argb)].toInt()]
    }

    private fun opaque(rgb: Int) = rgb or (0xFF shl 24)

    @Test
    fun theTables_holdOnlyPaletteIndices() {
        assertEquals(4096, colour.size)
        assertTrue(colour.all { it in COLOUR_PALETTE.indices })
        assertTrue(grey.all { it in GREY_PALETTE.indices })
        assertEquals(16, COLOUR_PALETTE.size)
        // Every colour of the palette is the nearest of some.
        assertEquals(16, colour.toSet().size)
    }

    @Test
    fun paperAndInk_stayAsTheyAre() {
        assertEquals(opaque(0xFFFFFF), reduced(colour, opaque(0xFFFFFF)))
        assertEquals(opaque(0x000000), reduced(colour, opaque(0x000000)))
        assertEquals(opaque(0xFFFFFF), reduced(grey, opaque(0xFFFFFF)))
        assertEquals(opaque(0x000000), reduced(grey, opaque(0x000000)))
        // A PDF's near-white paper, and a text edge's light grey.
        assertEquals(opaque(0xFFFFFF), reduced(colour, opaque(0xFDFDFD)))
        assertEquals(opaque(0xCCCCCC), reduced(colour, opaque(0xB0B0B0)))
    }

    @Test
    fun penColours_stayAsTheyAre() {
        for (pen in ToolbarPen.COLOR_CANDIDATES - PURPLE) assertEquals(pen, reduced(colour, pen))
        // Purple, the one pen colour left out, comes out dark grey.
        assertEquals(opaque(0x444444), reduced(colour, PURPLE))
        // A yellow highlighter over white.
        assertEquals(opaque(0xFFFF99), reduced(colour, opaque(0xFFFF99)))
        // A green not offered to pens goes to the pens' green.
        assertEquals(opaque(0x00FF00), reduced(colour, opaque(0x00C000)))
    }

    @Test
    fun theDefaultHighlighter_isNotWhite() {
        // Light grey at 40% over white, as the default marker draws.
        val tint = opaque(0xEBEBEB)
        assertEquals(tint, reduced(colour, tint))
        assertEquals(opaque(0xDDDDDD), reduced(grey, tint))
    }

    @Test
    fun onGreys_coloursGoByLightness() {
        // Pure blue is dark, yellow is light, whatever their distance in RGB.
        assertEquals(opaque(0x000000), reduced(grey, opaque(0x0000FF)))
        assertEquals(opaque(0xDDDDDD), reduced(grey, opaque(0xFFFF00)))
    }

    @Test
    fun transparentPixels_countAsWhite() {
        assertEquals(opaque(0xFFFFFF), reduced(colour, 0x00000000))
        assertEquals(opaque(0xFFFFFF), reduced(grey, 0x00000000))
        // A quarter-opaque black over white is light grey.
        assertEquals(opaque(0xDDDDDD), reduced(grey, 0x40000000))
    }

    private companion object {
        const val PURPLE = 0xFF800080.toInt()
    }
}
