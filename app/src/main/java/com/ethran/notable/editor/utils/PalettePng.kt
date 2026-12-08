package com.ethran.notable.editor.utils

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

// Deflate level of the image data. Android's WebP encoder writes lossless files with libwebp's
// fastest method only, whatever the effort asked: on a NoteAir4C's pages in 16 colours they came
// out 60% larger than this PNG, whose 4-bit pixels a plain deflate packs well.
private const val DEFLATE_LEVEL = 9

private val SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

/**
 * Writes a [width] x [height] image of the colours of [palette] (at most 256, RGB in the low 24
 * bits) to [out] as a PNG with a palette, at the fewest bits a pixel that index it. [fillRow]
 * puts the palette indices of row y, [width] of them, into the array it is given.
 */
internal fun writePalettePng(
    out: OutputStream,
    width: Int,
    height: Int,
    palette: IntArray,
    fillRow: (y: Int, indices: ByteArray) -> Unit,
) {
    require(palette.size in 1..256) { "A PNG palette has 1 to 256 colours" }
    val bits = when {
        palette.size <= 2 -> 1
        palette.size <= 4 -> 2
        palette.size <= 16 -> 4
        else -> 8
    }
    val data = DataOutputStream(out)
    data.write(SIGNATURE)
    data.writeChunk("IHDR", ByteArrayOutputStream().also {
        DataOutputStream(it).apply {
            writeInt(width)
            writeInt(height)
            // Bit depth, colour type 3 (palette), deflate, no filters but per row, no interlace.
            writeByte(bits)
            writeByte(3)
            writeByte(0)
            writeByte(0)
            writeByte(0)
        }
    }.toByteArray())
    data.writeChunk("PLTE", ByteArray(palette.size * 3) { i -> (palette[i / 3] shr (16 - 8 * (i % 3))).toByte() })

    val pixels = ByteArrayOutputStream()
    val deflater = Deflater(DEFLATE_LEVEL)
    try {
        DeflaterOutputStream(pixels, deflater).use { deflated ->
            val indices = ByteArray(width)
            // A leading 0: the row is not filtered.
            val packed = ByteArray(1 + (width * bits + 7) / 8)
            val perByte = 8 / bits
            for (y in 0 until height) {
                fillRow(y, indices)
                packed.fill(0, 1)
                for (x in 0 until width) {
                    val shift = 8 - bits * (x % perByte + 1)
                    val at = 1 + x / perByte
                    packed[at] = (packed[at].toInt() or ((indices[x].toInt() and 0xFF) shl shift)).toByte()
                }
                deflated.write(packed)
            }
        }
    } finally {
        deflater.end()
    }
    data.writeChunk("IDAT", pixels.toByteArray())
    data.writeChunk("IEND", ByteArray(0))
    data.flush()
}

private fun DataOutputStream.writeChunk(type: String, content: ByteArray) {
    val typeBytes = type.toByteArray(Charsets.US_ASCII)
    writeInt(content.size)
    write(typeBytes)
    write(content)
    writeInt(CRC32().apply { update(typeBytes); update(content) }.value.toInt())
}
