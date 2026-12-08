package com.ethran.notable.editor.utils

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

class PalettePngTest {
    // An image whose pixel (x, y) is palette entry (x + 3y) mod size, read back by another decoder.
    private fun roundTrip(palette: IntArray, width: Int, height: Int) {
        val out = ByteArrayOutputStream()
        writePalettePng(out, width, height, palette) { y, indices ->
            for (x in 0 until width) indices[x] = ((x + 3 * y) % palette.size).toByte()
        }
        val image = ImageIO.read(ByteArrayInputStream(out.toByteArray()))
        assertEquals(width, image.width)
        assertEquals(height, image.height)
        for (y in 0 until height) for (x in 0 until width) {
            val expected = palette[(x + 3 * y) % palette.size] and 0xFFFFFF
            assertEquals("pixel $x,$y", expected, image.getRGB(x, y) and 0xFFFFFF)
        }
    }

    @Test
    fun sixteenColours_atFourBits_andAnOddWidth() = roundTrip(COLOUR_PALETTE, width = 37, height = 5)

    @Test
    fun fourGreys_atTwoBits_andWidthsThatEndMidByte() {
        for (width in 1..9) roundTrip(GREY_PALETTE, width, height = 3)
    }

    @Test
    fun twoColours_atOneBit() = roundTrip(intArrayOf(0x000000, 0xFFFFFF), width = 13, height = 4)
}
