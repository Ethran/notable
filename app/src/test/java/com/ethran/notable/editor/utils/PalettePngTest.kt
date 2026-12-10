package com.ethran.notable.editor.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.util.Random
import javax.imageio.ImageIO

class PalettePngTest {
    // An image of palette entries given by [entry], read back by another decoder.
    private fun roundTrip(
        palette: IntArray, width: Int, height: Int, bits: Int,
        entry: (x: Int, y: Int) -> Int = { x, y -> (x + 3 * y) % palette.size },
    ): ByteArray {
        val out = ByteArrayOutputStream()
        writePalettePng(out, width, height, palette) { y, indices ->
            for (x in 0 until width) indices[x] = entry(x, y).toByte()
        }
        val png = out.toByteArray()
        // After the signature, IHDR length, type, width and height.
        assertEquals("PNG bit depth", bits, png[24].toInt())
        assertEquals("indexed PNG", 3, png[25].toInt())
        val image = ImageIO.read(ByteArrayInputStream(png))
        assertEquals(width, image.width)
        assertEquals(height, image.height)
        for (y in 0 until height) for (x in 0 until width) {
            val expected = palette[entry(x, y)] or 0xFF000000.toInt()
            val actual = image.getRGB(x, y)
            if (actual != expected) assertEquals("pixel $x,$y", expected, actual)
        }
        return png
    }

    @Test
    fun sixteenColours_atFourBits_andAnOddWidth() {
        roundTrip(COLOUR_PALETTE, width = 37, height = 5, bits = 4)
    }

    @Test
    fun fourGreys_atTwoBits_withRowsEndingMidByte() {
        roundTrip(GREY_PALETTE, width = 7, height = 5, bits = 2)
    }

    // Noise doesn't compress, so its data takes several IDAT chunks.
    @Test
    fun noise_overSeveralChunks() {
        val random = Random(1)
        val width = 601
        val height = 500
        val noise = IntArray(width * height) { random.nextInt(16) }
        val png = roundTrip(COLOUR_PALETTE, width, height, bits = 4) { x, y -> noise[y * width + x] }
        DataInputStream(ByteArrayInputStream(png, 8, png.size - 8)).use { chunks ->
            var idatCount = 0
            while (chunks.available() > 0) {
                val length = chunks.readInt()
                if (chunks.readInt() == 0x49444154) idatCount++ // IDAT
                chunks.skipNBytes(length.toLong() + 4) // payload and CRC
            }
            assertTrue("fixture must exercise multiple IDAT flushes", idatCount >= 3)
        }
    }

    @Test
    fun eightBitIndices_includeUnsignedByteValues() {
        val palette = IntArray(256) { (it shl 16) or ((255 - it) shl 8) or (it * 7 and 0xFF) }
        roundTrip(palette, width = 256, height = 2, bits = 8)
    }

    @Test
    fun twoColours_atOneBit() {
        roundTrip(intArrayOf(0x000000, 0xFFFFFF), width = 13, height = 4, bits = 1)
    }
}
