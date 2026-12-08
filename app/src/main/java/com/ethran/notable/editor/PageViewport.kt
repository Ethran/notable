package com.ethran.notable.editor

import android.graphics.Matrix
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.toOffset
import com.ethran.notable.editor.utils.div
import com.ethran.notable.editor.utils.minus
import com.ethran.notable.editor.utils.plus
import com.ethran.notable.editor.utils.times
import kotlin.math.roundToInt

/**
 * How a page is viewed: [scroll] is the page point at the top left corner of the view, in page
 * coordinates, and [zoom] is the scale from page to screen.
 */
data class PageViewport(val scroll: Offset = Offset.Zero, val zoom: Float = 1f) {
    /**
     * Whether a view drawn at this viewport can be reused for [other]: the same zoom, and the same
     * scroll after rounding to whole page pixels, since the scroll is saved as whole pixels.
     */
    fun matches(other: PageViewport): Boolean =
        zoom == other.zoom && scroll.round() == other.scroll.round()

    /** Where [rect], in page coordinates, is on screen. */
    fun toScreen(rect: Rect): Rect = (rect - scroll) * zoom

    /** Where [rect], on screen, is on the page. */
    fun toPage(rect: Rect): Rect = rect / zoom + scroll

    /**
     * Moves a screen drawn at this viewport to where [to] shows the same page points: a page point
     * this viewport draws at `(point - scroll) * zoom`, [to] draws at `(point - to.scroll) * to.zoom`.
     */
    fun screenTransformTo(to: PageViewport): Matrix = Matrix().apply {
        val scale = to.zoom / zoom
        setScale(scale, scale)
        postTranslate((scroll.x - to.scroll.x) * to.zoom, (scroll.y - to.scroll.y) * to.zoom)
    }

    /** This viewport moved by [screenPixels] on the screen. */
    fun shiftedBy(screenPixels: IntOffset): PageViewport =
        copy(scroll = scroll + screenPixels.toOffset() / zoom)

    /**
     * The move towards [target] in whole screen pixels, with the [remainder] of the last move, so a
     * screen shifted by them shows the page where the viewport reached draws it. [fit] keeps the
     * viewport on the sheet; a move that rounds past its edge stops at the whole pixels short of it.
     */
    fun wholePixelShiftTo(
        target: PageViewport,
        remainder: Offset,
        fit: (PageViewport) -> PageViewport,
    ): WholePixelShift {
        val wanted = (fit(target).scroll - scroll) * zoom + remainder
        val movement = IntOffset(wanted.x.roundToInt(), wanted.y.roundToInt())
        val shifted = shiftedBy(movement)
        val fitted = fit(shifted)
        if (fitted == shifted) return WholePixelShift(movement, shifted, wanted - movement.toOffset())
        val allowed = (fitted.scroll - scroll) * zoom
        val inside = IntOffset(allowed.x.toInt(), allowed.y.toInt())
        return WholePixelShift(inside, shiftedBy(inside), Offset.Zero)
    }
}

/** A screen moved by [movement] whole pixels to [viewport], [remainder] left for the next move. */
data class WholePixelShift(val movement: IntOffset, val viewport: PageViewport, val remainder: Offset)
