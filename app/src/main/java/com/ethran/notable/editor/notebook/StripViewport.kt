package com.ethran.notable.editor.notebook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.editor.PageViewport
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// Once more pages than this fit on the screen, they are only to be looked at: three are still edited, four not.
private const val MAX_EDITABLE_PAGES = 3.5

// But pages at least this much of the view's width are large enough to write on, however many fit, as slides do.
private const val MIN_EDITABLE_WIDTH = 0.5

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

    private val bounds = IntRect(0, 0, size.width, size.height)

    // The view's top left corner, in screen pixels from the strip's.
    private val left = ((focus.left + viewport.scroll.x.toDouble()) * zoom).roundToInt()
    private val top = ((focus.top + viewport.scroll.y.toDouble()) * zoom).roundToInt()

    // Overviews are zoomed out further than this.
    private val overviewZoom = min(size.height / (layout.medianHeight * MAX_EDITABLE_PAGES), size.width * MIN_EDITABLE_WIDTH / layout.width)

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

    /** Where the strip's top left corner lies on the screen: what the desk moves with. */
    val origin: IntOffset get() = IntOffset(-left, -top)

    /** Where the whole strip lies on the screen, cut to the view: the same whichever page has the focus. */
    val screenArea: IntRect
        get() = IntRect(
            screenX(0).coerceIn(0, size.width), screenY(0).coerceIn(0, size.height),
            screenX(layout.width).coerceIn(0, size.width), screenY(layout.height).coerceIn(0, size.height),
        )

    // Pages are looked up by where they are drawn, so a screen pixel belongs to the page that is seen there.

    /** The page under the screen point [y] down the view; past an end of the strip, the nearest one. */
    fun pageAt(y: Float): PlacedPage = layout.pages.lastOrNull { screenY(it.top) <= y } ?: layout.pages.first()

    /** The page at the middle of the view. */
    val centrePage: PlacedPage get() = pageAt(size.height / 2f)

    /** The pages whose sheets show from [top] to [bottom] of the screen, by default in the whole view. */
    fun visiblePages(top: Int = 0, bottom: Int = size.height): List<PlacedPage> =
        layout.pages.filter { screenY(it.bottom) > top && screenY(it.top) < bottom }

    /**
     * The pages to draw the screen with from [top] to [bottom], by default the whole view: those there,
     * and the one before and after them, whose ink may run over onto them.
     */
    fun pagesToDraw(top: Int = 0, bottom: Int = size.height): List<PlacedPage> {
        val first = pageAt(top.toFloat()).index - 1
        val last = pageAt(bottom - 1f).index + 1 // the row at bottom isn't drawn any more
        return layout.pages.subList(first.coerceAtLeast(0), last.coerceAtMost(layout.pages.lastIndex) + 1)
    }

    /**
     * Where [page]'s ink shows on the screen: over itself and the pages next to it ([NotebookLayout.contentSpan]),
     * so that ink over a break shows whole, and beside them, above the first page and below the last too.
     */
    fun contentArea(page: PlacedPage): IntRect {
        val span = layout.contentSpan(page)
        val top = if (page.index == 0) minOf(0, screenY(span.first)) else screenY(span.first)
        val bottom = if (page.index == layout.pages.lastIndex) maxOf(size.height, screenY(span.last)) else screenY(span.last)
        return IntRect(0, top, size.width, bottom)
    }

    /**
     * The part of the view that [page] shows in: its sheet, and its ink, which lies at [content] of the screen, where
     * that runs over the pages next to it. Empty if there is none.
     */
    fun visibleAreaOf(page: PlacedPage, content: IntRect): IntRect {
        val sheet = screenAreaOf(page).intersect(bounds)
        val over = content.intersect(contentArea(page)).intersect(bounds)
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
    fun scrollNeededFor(area: IntRect): Offset {
        val isBeside = area.right <= 0 || area.left >= size.width
        return Offset(if (isBeside) area.center.x - size.width / 2f else 0f, area.center.y - size.height / 2f)
    }

    private fun screenX(x: Int) = (x * zoom).roundToInt() - left
    private fun screenY(y: Int) = (y * zoom).roundToInt() - top
}
