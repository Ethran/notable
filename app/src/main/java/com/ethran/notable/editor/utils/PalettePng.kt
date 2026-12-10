package com.ethran.notable.editor.utils

import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

// Deflate level of the image data. Level 9 took about 4 times as long for files 10% smaller.
private const val DEFLATE_LEVEL = 6

// The compressed image is written in IDAT chunks of this size, so it is never held whole.
private const val CHUNK_SIZE = 64 * 1024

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
    val png = DataOutputStream(out)
    png.write(SIGNATURE)
    // Bit depth, colour type 3 (palette), deflate, filter method 0 (a filter byte per row), no interlace.
    val header = ByteBuffer.allocate(13).putInt(width).putInt(height)
        .put(bits.toByte()).put(3).put(0).put(0).put(0).array()
    png.writeChunk("IHDR", header, header.size)
    val colours = ByteArray(palette.size * 3) { i -> (palette[i / 3] shr (16 - 8 * (i % 3))).toByte() }
    png.writeChunk("PLTE", colours, colours.size)

    val deflater = Deflater(DEFLATE_LEVEL)
    try {
        DeflaterOutputStream(IdatStream(png), deflater, CHUNK_SIZE).use { deflated ->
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
    png.writeChunk("IEND", ByteArray(0), 0)
    png.flush()
}

// Writes what it is given to [png] as IDAT chunks of up to CHUNK_SIZE bytes; closing it writes the
// last one and leaves [png] open.
private class IdatStream(private val png: DataOutputStream) : OutputStream() {
    private val buffer = ByteArray(CHUNK_SIZE)
    private var size = 0

    override fun write(b: Int) {
        if (size == buffer.size) writeChunk()
        buffer[size++] = b.toByte()
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        var from = off
        val end = off + len
        while (from < end) {
            if (size == buffer.size) writeChunk()
            val n = minOf(end - from, buffer.size - size)
            System.arraycopy(b, from, buffer, size, n)
            size += n
            from += n
        }
    }

    override fun close() {
        if (size > 0) writeChunk()
    }

    private fun writeChunk() {
        png.writeChunk("IDAT", buffer, size)
        size = 0
    }
}

private fun DataOutputStream.writeChunk(type: String, content: ByteArray, length: Int) {
    val typeBytes = type.toByteArray(Charsets.US_ASCII)
    writeInt(length)
    write(typeBytes)
    write(content, 0, length)
    val crc = CRC32()
    crc.update(typeBytes)
    crc.update(content, 0, length)
    writeInt(crc.value.toInt())
}
