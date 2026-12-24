package com.ethran.notable.editor.notebook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import com.ethran.notable.editor.PageViewport
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A [layout] as a view [width] x [height] shows it: [focus], the page the toolbar shows, at [viewport],
 * and the other pages around it. A scroll or another focus makes another one.
 *
 * Pages lie on whole screen pixels. Where they lie along the strip is rounded for the zoom alone,
 * and the view's own place once for all of them, so scrolling by whole pixels moves every page by
 * just as many, and moving the focus moves none.
 */
class StripView(
    val layout: NotebookLayout,
    val focus: PlacedPage,
    val viewport: PageViewport,
    val width: Int,
    val height: Int,
) {
    // In doubles: positions along the strip of a long notebook don't fit a float to the pixel.
    private val zoom = viewport.zoom.toDouble()

    private val bounds = IntRect(0, 0, width, height)

    // The view's top left corner, in screen pixels from the strip's.
    private val left = ((focus.left + viewport.scroll.x.toDouble()) * zoom).roundToInt()
    private val top = ((focus.top + viewport.scroll.y.toDouble()) * zoom).roundToInt()

    /** The viewport at which this view shows [page]. */
    fun viewportOf(page: PlacedPage): PageViewport {
        if (page == focus) return viewport
        val apart = Offset((focus.left - page.left).toFloat(), (focus.top - page.top).toFloat())
        return viewport.copy(scroll = viewport.scroll + apart)
    }

    /**
     * [viewport] moved by less than a pixel, to where this view draws the pages. Scrolled by whole
     * pixels from there, a view draws them exactly that far away.
     */
    fun onWholePixels(): PageViewport = viewport.copy(
        scroll = Offset((left / zoom - focus.left).toFloat(), (top / zoom - focus.top).toFloat()),
    )

    /** The same view with the focus on [page]: nothing on the screen moves. */
    fun focusedOn(page: PlacedPage) = StripView(layout, page, viewportOf(page), width, height)

    /** Where [page]'s sheet lies on the screen, not cut to the view. */
    fun onScreen(page: PlacedPage) =
        IntRect(screenX(page.left), screenY(page.top), screenX(page.right), screenY(page.bottom))

    /** Where the strip's top left corner lies on the screen: what the desk moves with. */
    val origin: IntOffset get() = IntOffset(-left, -top)

    /** Where the whole strip lies on the screen, cut to the view: the same whichever page has the focus. */
    val area: IntRect
        get() = IntRect(
            screenX(0).coerceIn(0, width), screenY(0).coerceIn(0, height),
            screenX(layout.width).coerceIn(0, width), screenY(layout.height).coerceIn(0, height),
        )

    /** The sheets on the screen, each cut to the view: the strip without the gaps between its pages. */
    val sheets: List<IntRect>
        get() = pagesBetween().map { onScreen(it).intersect(bounds) }.filterNot { it.isEmpty }

    /** The page under the screen point [y] down the view; in a gap or past an end, the nearest one. */
    fun pageAt(y: Float): PlacedPage = layout.pageAt(stripY(y))

    /** The page at the middle of the view. */
    val centrePage: PlacedPage get() = pageAt(height / 2f)

    /** The pages whose sheets show between [top] and [bottom] of the screen, by default in the view. */
    fun pagesBetween(top: Int = 0, bottom: Int = height): List<PlacedPage> =
        layout.pagesBetween(stripY(top.toFloat()), stripY(bottom.toFloat()))

    /** The pages whose ink may show between [top] and [bottom] of the screen, by default in the view. */
    fun pagesReaching(top: Int = 0, bottom: Int = height): List<PlacedPage> =
        layout.pagesReaching(stripY(top.toFloat()), stripY(bottom.toFloat()))

    /**
     * Up to [most] pages to keep loaded: first those on the screen, which the pen waits for, then those
     * whose ink may show there. Of each, the nearest to the middle of the view first.
     */
    fun pagesToHold(most: Int): List<PlacedPage> {
        val middle = centrePage.index
        val onScreen = pagesBetween().toSet()
        return pagesReaching().sortedWith(compareBy({ it !in onScreen }, { abs(it.index - middle) })).take(most)
    }

    /**
     * Where [page]'s ink shows on the screen: over itself and the pages next to it ([NotebookLayout.inkSpan]),
     * so that ink over a break shows whole. As wide as its sheet, or, [beside] the sheets too, as the view.
     */
    fun inkArea(page: PlacedPage, beside: Boolean): IntRect {
        val span = layout.inkSpan(page)
        if (!beside) return onScreen(page).copy(top = screenY(span.first), bottom = screenY(span.last))
        // Beside the pages includes above the first one and below the last.
        val top = if (page.index == 0) minOf(0, screenY(span.first)) else screenY(span.first)
        val bottom = if (page.index == layout.pages.lastIndex) maxOf(height, screenY(span.last)) else screenY(span.last)
        return IntRect(0, top, width, bottom)
    }

    /** The part of [page]'s [inkArea] in the view; empty if there is none. */
    fun inkInView(page: PlacedPage, beside: Boolean): IntRect = inkArea(page, beside).intersect(bounds)

    private fun screenX(x: Int) = (x * zoom).roundToInt() - left
    private fun screenY(y: Int) = (y * zoom).roundToInt() - top
    private fun stripY(y: Float) = (top + y) / zoom
}
