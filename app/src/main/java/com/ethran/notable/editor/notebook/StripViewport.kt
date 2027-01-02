package com.ethran.notable.editor.notebook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.editor.PageViewport
import kotlin.math.roundToInt

/**
 * A [layout] as a view of [size] pixels shows it: [focus], the page the toolbar shows, at [viewport],
 * and the other pages around it. A scroll or another focus makes another one.
 *
 * Pages lie on whole screen pixels. Where they lie along the strip is rounded for the zoom alone,
 * and the view's own place once for all of them, so scrolling by whole pixels moves every page by
 * just as many, and moving the focus moves none.
 */
class StripViewport(
    val layout: NotebookLayout,
    val focus: PlacedPage,
    val viewport: PageViewport,
    val size: IntSize,
) {
    // In doubles: positions along the strip of a long notebook don't fit a float to the pixel.
    private val zoom = viewport.zoom.toDouble()

    // The view's top left corner, in screen pixels from the strip's.
    private val left = ((focus.left + viewport.scroll.x.toDouble()) * zoom).roundToInt()
    private val top = ((focus.top + viewport.scroll.y.toDouble()) * zoom).roundToInt()

    /** The viewport at which this view shows [page]. */
    fun viewportOf(page: PlacedPage): PageViewport {
        if (page == focus) return viewport
        val offset = Offset((focus.left - page.left).toFloat(), (focus.top - page.top).toFloat())
        return viewport.copy(scroll = viewport.scroll + offset)
    }

    /**
     * [viewport] moved by less than a pixel, to where this view draws the pages. Scrolled by whole
     * pixels from there, a view draws them exactly that far away.
     */
    fun roundedToPixels(): PageViewport = viewport.copy(
        scroll = Offset((left / zoom - focus.left).toFloat(), (top / zoom - focus.top).toFloat()),
    )

    /** Where [page]'s sheet lies on the screen, not cut to the view. */
    fun screenAreaOf(page: PlacedPage) =
        IntRect(screenX(page.left), screenY(page.top), screenX(page.right), screenY(page.bottom))

    /** Where the whole strip lies on the screen, cut to the view: the same whichever page has the focus. */
    val area: IntRect
        get() = IntRect(
            screenX(0).coerceIn(0, size.width), screenY(0).coerceIn(0, size.height),
            screenX(layout.width).coerceIn(0, size.width), screenY(layout.height).coerceIn(0, size.height),
        )

    /** The page under the screen point [y] down the view; past an end, the nearest one. */
    fun pageAt(y: Float): PlacedPage = layout.pageAt(stripY(y))

    /** The page at the middle of the view. */
    val centrePage: PlacedPage get() = pageAt(size.height / 2f)

    /** The pages whose sheets show between [top] and [bottom] of the screen, by default in the view. */
    fun pagesBetween(top: Int = 0, bottom: Int = size.height): List<PlacedPage> =
        layout.pagesBetween(stripY(top.toFloat()), stripY(bottom.toFloat()))

    /** The pages whose ink may show between [top] and [bottom] of the screen, by default in the view. */
    fun pagesWithContentBetween(top: Int = 0, bottom: Int = size.height): List<PlacedPage> =
        layout.pagesWithContentBetween(stripY(top.toFloat()), stripY(bottom.toFloat()))

    private fun screenX(x: Int) = (x * zoom).roundToInt() - left
    private fun screenY(y: Int) = (y * zoom).roundToInt() - top
    private fun stripY(y: Float) = (top + y) / zoom
}
