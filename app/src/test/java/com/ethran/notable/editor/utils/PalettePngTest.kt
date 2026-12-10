package com.ethran.notable.editor.utils

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Random
import javax.imageio.ImageIO

class PalettePngTest {
    // An image of palette entries given by [entry], read back by another decoder.
    private fun roundTrip(
        palette: IntArray, width: Int, height: Int,
        entry: (x: Int, y: Int) -> Int = { x, y -> (x + 3 * y) % palette.size },
    ) {
        val out = ByteArrayOutputStream()
        writePalettePng(out, width, height, palette) { y, indices ->
            for (x in 0 until width) indices[x] = entry(x, y).toByte()
        }
        val image = ImageIO.read(ByteArrayInputStream(out.toByteArray()))
        assertEquals(width, image.width)
        assertEquals(height, image.height)
        for (y in 0 until height) for (x in 0 until width) {
            val expected = palette[entry(x, y)] and 0xFFFFFF
            assertEquals("pixel $x,$y", expected, image.getRGB(x, y) and 0xFFFFFF)
        }
    }

    @Test
    fun sixteenColours_atFourBits_andAnOddWidth() = roundTrip(COLOUR_PALETTE, width = 37, height = 5)

    @Test
    fun fourGreys_atTwoBits_andWidthsThatEndMidByte() {
        for (width in 1..9) roundTrip(GREY_PALETTE, width, height = 3)
    }

    // Noise doesn't compress, so its data takes several IDAT chunks.
    @Test
    fun noise_overSeveralChunks() {
        val random = Random(1)
        val noise = Array(400) { IntArray(500) { random.nextInt(16) } }
        roundTrip(COLOUR_PALETTE, width = 500, height = 400) { x, y -> noise[y][x] }
    }

    @Test
    fun twoHundredColours_atEightBits() {
        val palette = IntArray(200) { (it shl 16) or ((255 - it) shl 8) or (it * 7 and 0xFF) }
        roundTrip(palette, width = 31, height = 9)
    }

    @Test
    fun twoColours_atOneBit() = roundTrip(intArrayOf(0x000000, 0xFFFFFF), width = 13, height = 4)
}
