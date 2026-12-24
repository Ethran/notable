package com.ethran.notable.editor.notebook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import com.ethran.notable.editor.PageViewport
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// Once more pages than this fit on the screen, they are too small to work on, and too many to load.
private const val MOST_PAGES = 8

/**
 * A [layout] as a view [width] x [height] shows it: [focus], the page the toolbar shows, at [viewport],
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
    val width: Int,
    val height: Int,
) {
    // In doubles: positions along the strip of a long notebook don't fit a float to the pixel.
    private val zoom = viewport.zoom.toDouble()

    private val bounds = IntRect(0, 0, width, height)

    // The view's top left corner, in screen pixels from the strip's.
    private val left = ((focus.left + viewport.scroll.x.toDouble()) * zoom).roundToInt()
    private val top = ((focus.top + viewport.scroll.y.toDouble()) * zoom).roundToInt()

    // Overviews are zoomed out further than this. For pages of different heights it goes by their average.
    private val overviewZoom = height.toDouble() * layout.pages.size / layout.height / MOST_PAGES

    /**
     * Whether the pages are only to be looked at, as their previews. That goes by the zoom alone: a scroll
     * doesn't change it.
     */
    val isOverview: Boolean get() = zoom < overviewZoom

    /** How many pixels wide [page]'s preview is read: as it shows now, or for an overview as in the largest one. */
    fun previewWidth(page: PlacedPage): Int = ceil(page.sheet.width * max(zoom, overviewZoom)).toInt()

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
     * Where [page]'s ink shows on the screen: over itself and the pages next to it ([NotebookLayout.inkSpan]),
     * so that ink over a break shows whole, and beside them, above the first page and below the last too.
     */
    fun inkArea(page: PlacedPage): IntRect {
        val span = layout.inkSpan(page)
        val top = if (page.index == 0) minOf(0, screenY(span.first)) else screenY(span.first)
        val bottom = if (page.index == layout.pages.lastIndex) maxOf(height, screenY(span.last)) else screenY(span.last)
        return IntRect(0, top, width, bottom)
    }

    /**
     * The part of the view that [page] shows in: its sheet, and its ink, which lies at [ink] of the screen, where
     * that runs over the pages next to it. Empty if there is none.
     */
    fun partOf(page: PlacedPage, ink: IntRect): IntRect {
        val sheet = onScreen(page).intersect(bounds)
        val over = ink.intersect(inkArea(page)).intersect(bounds)
        return when {
            sheet.isEmpty -> over
            over.isEmpty -> sheet
            else -> IntRect(
                min(sheet.left, over.left), min(sheet.top, over.top),
                max(sheet.right, over.right), max(sheet.bottom, over.bottom),
            )
        }
    }

    /** Whether some of [area] of the screen is in the view. */
    fun shows(area: IntRect): Boolean = area.overlaps(bounds)

    /**
     * How far to scroll, in screen pixels, to have [area], which is off the screen, at the middle of the view: up
     * or down alone, unless it lies beside the view.
     */
    fun wayTo(area: IntRect): Offset {
        val isBeside = area.right <= 0 || area.left >= width
        return Offset(if (isBeside) area.center.x - width / 2f else 0f, area.center.y - height / 2f)
    }

    private fun screenX(x: Int) = (x * zoom).roundToInt() - left
    private fun screenY(y: Int) = (y * zoom).roundToInt() - top
    private fun stripY(y: Float) = (top + y) / zoom
}
