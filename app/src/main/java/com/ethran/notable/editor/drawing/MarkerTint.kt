package com.ethran.notable.editor.drawing

import kotlin.math.roundToInt

// How much of its colour a highlighter band keeps; the rest is white.
private const val MARKER_STRENGTH = 0.4f

/**
 * The opaque colour a highlighter of [colour] draws its band in: [colour] mixed with white. Pure
 * arithmetic, so the thumbnail palette can use it in unit tests too.
 */
internal fun markerTint(colour: Int): Int {
    fun channel(shift: Int) = (255 + ((colour shr shift and 0xFF) - 255) * MARKER_STRENGTH).roundToInt() shl shift
    return (0xFF shl 24) or channel(16) or channel(8) or channel(0)
}
