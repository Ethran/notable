package com.ethran.notable.editor

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.data.model.SheetSize
import kotlin.math.ceil
import kotlin.math.floor

/*
 * Where a page with a sheet sits in a view [viewWidth] x [viewHeight] pixels. The page is its sheet;
 * a notebook shown as one strip is an area holding all of its pages' sheets, in the coordinates of
 * one of them, so the functions here take an area ([SheetSize.area]).
 * Panning and zooming may take the view past the area's edges until half of it shows the view
 * around the area, on either axis ([fittedToArea]). Opening a page, a resize and a reset frame the
 * area instead ([framedOnArea]): centred along an axis where it is shorter than the view, within
 * its edges where it is longer. A page without a sheet (null) is an infinite canvas: it only never
 * goes left of or above its origin.
 */

/** This sheet's area, in its page's coordinates. */
val SheetSize.area: IntRect
    get() = IntRect(0, 0, width, height)

/**
 * What a view moves over, in the coordinates of the page it shows (null: an infinite canvas): [whole] is
 * what panning and the pen are kept to, [framed] what a fit frames. Both are the page's [sheet], or in a
 * notebook's strip the whole strip, framed at the page's width.
 */
internal data class Extent(val sheet: SheetSize?, val whole: IntRect?, val framed: IntRect?) {
    /** That of a page by itself. */
    constructor(sheet: SheetSize?) : this(sheet, whole = sheet?.area, framed = sheet?.area)
}

/**
 * Where [area] lies on a view [viewWidth] x [viewHeight] showing its page at [viewport], cut to the
 * view: the whole view when the area covers it or there is none. Rounded towards the area, so the
 * strips around it cover all of the view outside it.
 */
fun areaOnView(area: IntRect?, viewport: PageViewport, viewWidth: Int, viewHeight: Int): IntRect {
    if (area == null) return IntRect(0, 0, viewWidth, viewHeight)
    val (scroll, zoom) = viewport
    val left = startOnView((area.left - scroll.x) * zoom)
    val top = startOnView((area.top - scroll.y) * zoom)
    val right = endOnView((area.right - scroll.x) * zoom, viewWidth)
    val bottom = endOnView((area.bottom - scroll.y) * zoom, viewHeight)
    return IntRect(left, top, right.coerceAtLeast(left), bottom.coerceAtLeast(top))
}

// Less than half a pixel inside the view is float rounding of a framed sheet, not a strip.
private fun startOnView(at: Float): Int = if (at < 0.5f) 0 else ceil(at).toInt()
private fun endOnView(at: Float, view: Int): Int = if (at > view - 0.5f) view else floor(at).toInt()

/**
 * [viewport] moved to where panning and zooming may take a view [viewWidth] x [viewHeight] of [area]:
 * no more than half the view past any of its edges.
 */
fun fittedToArea(viewport: PageViewport, area: IntRect?, viewWidth: Int, viewHeight: Int): PageViewport {
    fun fit(start: Int, end: Int, viewLength: Int, scroll: Float): Float {
        val half = viewLength / viewport.zoom / 2
        return scroll.coerceIn(start - half, end - half)
    }
    val scroll = viewport.scroll
    if (area == null) return viewport.copy(scroll = Offset(scroll.x.coerceAtLeast(0f), scroll.y.coerceAtLeast(0f)))
    return viewport.copy(
        scroll = Offset(
            fit(area.left, area.right, viewWidth, scroll.x),
            fit(area.top, area.bottom, viewHeight, scroll.y),
        ),
    )
}

/**
 * [viewport] moved to frame [area] in a view [viewWidth] x [viewHeight]: centred along an axis where
 * the area is shorter than the view, kept within its edges where it is longer.
 */
fun framedOnArea(viewport: PageViewport, area: IntRect?, viewWidth: Int, viewHeight: Int): PageViewport {
    fun frame(start: Int, end: Int, viewLength: Int, scroll: Float): Float {
        val slack = end - start - viewLength / viewport.zoom
        return if (slack < 0f) start + slack / 2f else scroll.coerceIn(start.toFloat(), start + slack)
    }
    val scroll = viewport.scroll
    if (area == null) return viewport.copy(scroll = Offset(scroll.x.coerceAtLeast(0f), scroll.y.coerceAtLeast(0f)))
    return viewport.copy(
        scroll = Offset(
            frame(area.left, area.right, viewWidth, scroll.x),
            frame(area.top, area.bottom, viewHeight, scroll.y),
        ),
    )
}

/** A page's viewport when a view [viewWidth] x [viewHeight] left it. */
data class LeftViewport(val viewport: PageViewport, val viewWidth: Int, val viewHeight: Int)

/**
 * The viewport a page with [sheet] opens at in a view [viewWidth] x [viewHeight]: the one it was
 * [left] at, if left at this size; otherwise its scroll — [left]'s, or the [saved] one — at [zoom],
 * since a zoom chosen at another size fits no page at this one, framed on the sheet.
 */
fun openingViewport(
    left: LeftViewport?,
    saved: Offset,
    zoom: Float,
    sheet: SheetSize?,
    viewWidth: Int,
    viewHeight: Int,
): PageViewport =
    if (left != null && left.viewWidth == viewWidth && left.viewHeight == viewHeight) {
        // Fitted all the same, in case the page's sheet changed since, as a sync download may.
        fittedToArea(left.viewport, sheet?.area, viewWidth, viewHeight)
    }
    else framedOnArea(PageViewport(left?.viewport?.scroll ?: saved, zoom), sheet?.area, viewWidth, viewHeight)

/** The zoom [fit] gives [sheet] in a view [viewWidth] wide; 1 for a page without a sheet. */
fun fitZoomFor(fit: FitMode, sheet: SheetSize?, viewWidth: Int): Float {
    if (fit == FitMode.REAL || sheet == null || sheet.width <= 0) return 1f
    return (viewWidth / sheet.width.toFloat()).coerceIn(MIN_ZOOM, MAX_ZOOM)
}
