package com.ethran.notable.editor.notebook

import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.editor.PageViewport
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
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

    /** The part of [page] that the view shows, in the page's coordinates. */
    fun areaInViewOf(page: PlacedPage): Rect = viewportOf(page).toPage(Rect(0, 0, size.width, size.height))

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

    /** Where the strip's top left corner lies on the screen: the desk moves with it. */
    val origin: IntOffset get() = IntOffset(-left, -top)

    /** Whether the view shows something of [page]'s sheet. Else it shows at most ink running over from it. */
    fun isOnScreen(page: PlacedPage): Boolean = screenAreaOf(page).overlaps(IntRect(0, 0, size.width, size.height))

    /** Where the last page ends on the screen, at the middle of what shows of it across the view. */
    val end: IntOffset
        get() = screenAreaOf(layout.pages.last()).run { IntOffset((max(left, 0) + min(right, size.width)) / 2, bottom) }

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
     * The [pagesToDraw] to keep in memory if that is at most [count], the most needed first: [focus], wherever it is, as page
     * commands need its data, and then from the middle of the view outwards.
     */
    fun pagesToLoad(count: Int): List<PlacedPage> {
        val centre = centrePage.index
        return (listOf(focus) + pagesToDraw().sortedBy { abs(it.index - centre) }).distinct().take(count)
    }

    /**
     * Where [page]'s ink shows on the screen: on its sheet and the pages before and after it, and beside them. Of the
     * first page above the strip too, and of the last one below it.
     */
    fun inkArea(page: PlacedPage): IntRect {
        val before = layout.pages.getOrNull(page.index - 1)
        val after = layout.pages.getOrNull(page.index + 1)
        val from = if (before != null) screenY(before.top) else min(0, screenY(page.top))
        val to = if (after != null) screenY(after.bottom) else max(size.height, screenY(page.bottom))
        return IntRect(0, from, size.width, to)
    }

    /** The part of the screen with [page]'s sheet and its [ink], which lies there on the screen. Null if neither is in view. */
    fun visibleAreaOf(page: PlacedPage, ink: IntRect?): IntRect? {
        val all = IntRect(0, 0, size.width, size.height)
        return listOfNotNull(screenAreaOf(page), ink?.intersect(inkArea(page)))
            .map { it.intersect(all) }.filterNot { it.isEmpty }
            .reduceOrNull { a, b -> IntRect(min(a.left, b.left), min(a.top, b.top), max(a.right, b.right), max(a.bottom, b.bottom)) }
    }

    private fun screenX(x: Int) = (x * zoom).roundToInt() - left
    private fun screenY(y: Int) = (y * zoom).roundToInt() - top
}
