package com.ethran.notable.editor.utils

import com.ethran.notable.editor.drawing.MARKER_STRENGTH
import com.ethran.notable.editor.ui.toolbar.model.ToolbarPen
import kotlin.math.roundToInt
import android.graphics.Color as AndroidColor

// The colours of a thumbnail on a colour screen: white paper, every colour a pen can be given but
// purple, and the tints of the three commonest highlighters (the default one, light grey, would
// otherwise come out as white). Ink keeps its exact colour; purple ink comes out dark grey, and
// anything else (a PDF's colours, other highlighters) as the nearest of these. Each PNG carries its
// own palette, so changing this list leaves older thumbnails readable, in the colours they were
// written with.
private val PEN_COLOURS = listOf(AndroidColor.WHITE) + (ToolbarPen.COLOR_CANDIDATES - PURPLE) +
    listOf(markerTint(AndroidColor.LTGRAY), markerTint(AndroidColor.YELLOW), markerTint(AndroidColor.BLUE))

/** The 16 colours of a thumbnail on a colour screen, opaque ARGB. */
internal val COLOUR_PALETTE: IntArray = PEN_COLOURS.distinct().map { it or OPAQUE }.toIntArray()
    .also { check(it.size <= 16) { "A thumbnail has at most 16 colours, 4 bits a pixel" } }

/**
 * The 4 greys of a thumbnail on a monochrome screen, opaque ARGB. The light one is dark enough
 * that the default highlighter doesn't come out as white.
 */
internal val GREY_PALETTE: IntArray = intArrayOf(0x000000, 0x666666, 0xDDDDDD, 0xFFFFFF).map { it or OPAQUE }.toIntArray()

private const val PURPLE = 0xFF800080.toInt()

private const val OPAQUE = 0xFF shl 24

// What a marker of [colour] draws over white (as penStrokes.kt does with ColorUtils).
private fun markerTint(colour: Int): Int {
    fun channel(shift: Int) = (255 + ((colour shr shift and 0xFF) - 255) * MARKER_STRENGTH).roundToInt() shl shift
    return OPAQUE or channel(16) or channel(8) or channel(0)
}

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
