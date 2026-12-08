package com.ethran.notable.editor.utils

// The colours page pictures are stored in, as a PNG with a palette ([writePalettePng]): two
// pixels a byte. A picture is shown only until the page is drawn. On a NoteAir4C's own PDF and
// handwriting pages, 16 colours took about half the size of lossy WebP at quality 50, which keeps
// every colour: text edges become harder, pale fills and some hues (olive, beige) come out as the
// nearest of these.
private val GREYS = intArrayOf(0x000000, 0x555555, 0xAAAAAA, 0xFFFFFF)

// Red, orange, yellow, green, blue, violet: strong ones for ink, pale ones for fills and highlighter.
private val HUES = intArrayOf(
    0xC80000, 0xC86400, 0xC8C800, 0x007800, 0x0050C8, 0x7800A0,
    0xEBBEBE, 0xEBD4BE, 0xEBEBBE, 0xBED9BE, 0xBED0EB, 0xD9BEE2,
)

/** The 16 colours of a picture on a colour screen, opaque ARGB. */
internal val COLOUR_PALETTE: IntArray = (GREYS + HUES).map { it or OPAQUE }.toIntArray()

/** The 4 greys of a picture on a monochrome screen, opaque ARGB. */
internal val GREY_PALETTE: IntArray = GREYS.map { it or OPAQUE }.toIntArray()

private const val OPAQUE = 0xFF shl 24

/**
 * A table from each colour of 4 bits a channel ([colourIndex]) to the index of the nearest of
 * [palette]: by distance in RGB, or with [byLightness] by lightness alone (for greys standing in
 * for colours, as a monochrome screen shows them).
 */
internal fun nearestColours(palette: IntArray, byLightness: Boolean): ByteArray = ByteArray(4096) { index ->
    // The middle of the range of 8-bit values the index stands for.
    val r = (index shr 8) * 16 + 8
    val g = (index shr 4 and 0xF) * 16 + 8
    val b = (index and 0xF) * 16 + 8
    palette.indices.minBy { i ->
        val colour = palette[i]
        val dr = r - (colour shr 16 and 0xFF)
        val dg = g - (colour shr 8 and 0xFF)
        val db = b - (colour and 0xFF)
        if (byLightness) {
            // Rec. 601 weights, in thousandths.
            val d = 299 * dr + 587 * dg + 114 * db
            d.toLong() * d
        } else
            (dr * dr + dg * dg + db * db).toLong()
    }.toByte()
}

/** The index into a [nearestColours] table of [argb], composited over white. */
internal fun colourIndex(argb: Int): Int {
    val a = argb ushr 24
    var r = argb shr 16 and 0xFF
    var g = argb shr 8 and 0xFF
    var b = argb and 0xFF
    if (a != 0xFF) {
        r = 255 - (255 - r) * a / 255
        g = 255 - (255 - g) * a / 255
        b = 255 - (255 - b) * a / 255
    }
    return (r shr 4 shl 8) or (g shr 4 shl 4) or (b shr 4)
}
