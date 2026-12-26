package com.ethran.notable.editor.utils

import com.ethran.notable.editor.ui.toolbar.model.ToolbarPen
import org.junit.Assert.assertEquals
import org.junit.Test

class ThumbnailPaletteTest {
    private val colour = nearestColours(COLOUR_PALETTE, byLightness = false)
    private val grey = nearestColours(GREY_PALETTE, byLightness = true)

    private fun colourOf(argb: Int) = COLOUR_PALETTE[colour[colourIndex(argb)].toInt()]

    private fun greyOf(argb: Int) = GREY_PALETTE[grey[colourIndex(argb)].toInt()]

    private fun opaque(rgb: Int) = rgb or (0xFF shl 24)

    @Test
    fun penColours_stayAsTheyAre() {
        for (pen in ToolbarPen.COLOR_CANDIDATES - PURPLE) {
            assertEquals("pen ${pen.toUInt().toString(16)}", pen, colourOf(pen))
        }
    }

    @Test
    fun commonHighlighterTintsStayVisible() {
        for (tint in listOf(0xEBEBEB, 0xFFFF99, 0x9999FF)) {
            assertEquals(opaque(tint), colourOf(opaque(tint)))
        }
        for (tint in listOf(0xEBEBEB, 0xFFFF99)) {
            assertEquals(opaque(0xDDDDDD), greyOf(opaque(tint)))
        }
    }

    @Test
    fun onGreys_coloursGoByLightness() {
        // Pure blue is dark, yellow is light, whatever their distance in RGB.
        assertEquals(opaque(0x000000), greyOf(opaque(0x0000FF)))
        assertEquals(opaque(0xDDDDDD), greyOf(opaque(0xFFFF00)))
    }

    @Test
    fun transparentPixelsAreCompositedOverWhite() {
        assertEquals(opaque(0xFFFFFF), colourOf(0x00000000))
        assertEquals(opaque(0xFFFFFF), greyOf(0x00000000))
        // A quarter-opaque black over white is light grey.
        assertEquals(opaque(0xDDDDDD), greyOf(0x40000000))
    }

    private companion object {
        const val PURPLE = 0xFF800080.toInt()
    }
}
