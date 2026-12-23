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
 * one of them, so the functions on an area serve both.
 * Panning and zooming may take the view past the sheet's edges until half of it shows the view
 * around the sheet, on either axis ([fittedToSheet]). Opening a page, a resize and a reset frame the
 * sheet instead ([framedOnSheet]): centred along an axis where it is shorter than the view, within
 * its edges where it is longer. A page without a sheet (null) is an infinite canvas: it only never
 * goes left of or above its origin.
 */

/**
 * Where [sheet] lies on a view [viewWidth] x [viewHeight] showing it at [viewport], cut to the view:
 * the whole view when the sheet covers it or the page has no sheet. Rounded towards the sheet, so
 * the strips around it cover all of the view outside it.
 */
fun sheetAreaFor(sheet: SheetSize?, viewport: PageViewport, viewWidth: Int, viewHeight: Int): IntRect =
    areaOnView(sheet?.area, viewport, viewWidth, viewHeight)

/** This sheet's area, in its page's coordinates. */
val SheetSize.area: IntRect
    get() = IntRect(0, 0, width, height)

/** [sheetAreaFor] of any [area] in page coordinates (null: an infinite canvas). */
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
 * [viewport] moved to where panning and zooming may take a view [viewWidth] x [viewHeight] of a page
 * with [sheet]: no more than half the view past any of the sheet's edges.
 */
fun fittedToSheet(viewport: PageViewport, sheet: SheetSize?, viewWidth: Int, viewHeight: Int): PageViewport =
    fittedToArea(viewport, sheet?.area, viewWidth, viewHeight)

/** [fittedToSheet] to any [area] in page coordinates (null: an infinite canvas). */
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
 * [viewport] moved to frame [sheet] in a view [viewWidth] x [viewHeight]: centred (a negative scroll)
 * along an axis where the sheet is shorter than the view, kept within the sheet's edges where it is
 * longer.
 */
fun framedOnSheet(viewport: PageViewport, sheet: SheetSize?, viewWidth: Int, viewHeight: Int): PageViewport =
    framedOnArea(viewport, sheet?.area, viewWidth, viewHeight)

/** [framedOnSheet] on any [area] in page coordinates (null: an infinite canvas). */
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
        fittedToSheet(left.viewport, sheet, viewWidth, viewHeight)
    }
    else framedOnSheet(PageViewport(left?.viewport?.scroll ?: saved, zoom), sheet, viewWidth, viewHeight)

/** The zoom [fit] gives [sheet] in a view [viewWidth] wide; 1 for a page without a sheet. */
fun fitZoomFor(fit: FitMode, sheet: SheetSize?, viewWidth: Int): Float {
    if (fit == FitMode.REAL || sheet == null || sheet.width <= 0) return 1f
    return (viewWidth / sheet.width.toFloat()).coerceIn(MIN_ZOOM, MAX_ZOOM)
}
