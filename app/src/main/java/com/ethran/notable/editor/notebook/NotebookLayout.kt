package com.ethran.notable.editor.notebook

import androidx.compose.ui.unit.IntRect
import com.ethran.notable.data.model.SheetSize

/** The desk between two pages of a strip, in page pixels. */
const val PAGE_GAP = 40

/** A page of a [NotebookLayout]: its [sheet], with its top left corner at ([left], [top]) of the strip. */
data class PlacedPage(
    val index: Int,
    val pageId: String,
    val sheet: SheetSize,
    val left: Int,
    val top: Int,
) {
    val right: Int get() = left + sheet.width
    val bottom: Int get() = top + sheet.height
}

/**
 * A notebook's pages in one vertical strip: in their order, [gap] apart, each centred on the widest.
 *
 * It only says how far the pages are from each other, in whole page pixels. What a view shows is
 * still given by the viewport of one of the pages ([StripView]), so ink keeps its page's
 * coordinates, and they stay as exact at the end of a long notebook as on its first page.
 */
class NotebookLayout(sheets: List<Pair<String, SheetSize>>, private val gap: Int = PAGE_GAP) {
    init {
        require(sheets.isNotEmpty()) { "A strip needs a page" }
    }

    /** As wide as the widest page. */
    val width: Int = sheets.maxOf { (_, sheet) -> sheet.width }

    val pages: List<PlacedPage> = buildList(sheets.size) {
        var top = 0
        sheets.forEachIndexed { index, (pageId, sheet) ->
            add(PlacedPage(index, pageId, sheet, left = (width - sheet.width) / 2, top = top))
            top += sheet.height + gap
        }
    }

    val height: Int = pages.last().bottom

    private val byId = pages.associateBy { it.pageId }

    /** The page [pageId], or null if the strip doesn't have it. */
    operator fun get(pageId: String): PlacedPage? = byId[pageId]

    /** The whole strip, in [page]'s coordinates: what a view may move over. */
    fun areaFrom(page: PlacedPage) = IntRect(-page.left, -page.top, width - page.left, height - page.top)

    /** The page at height [y] of the strip; in a gap or past an end, the nearest one. */
    fun pageAt(y: Double): PlacedPage {
        val page = pages[lastFrom(y)]
        val next = pages.getOrNull(page.index + 1) ?: return page
        return if (y - page.bottom > next.top - y) next else page
    }

    /** The pages with some of their sheet between [top] and [bottom] of the strip. */
    fun pagesBetween(top: Double, bottom: Double): List<PlacedPage> {
        val first = lastFrom(top).let { if (pages[it].bottom <= top) it + 1 else it }
        val last = lastFrom(bottom).let { if (pages[it].top >= bottom) it - 1 else it }
        return if (first > last) emptyList() else pages.subList(first, last + 1)
    }

    /**
     * The pages whose ink may show between [top] and [bottom] of the strip. A stroke stays whole on
     * the page it began on and shows over that page's neighbours too, but no further ([inkSpan]).
     */
    fun pagesReaching(top: Double, bottom: Double): List<PlacedPage> {
        val first = (lastFrom(top) - 1).coerceAtLeast(0)
        val last = (lastFrom(bottom) + 1).coerceAtMost(pages.lastIndex)
        return pages.subList(first, last + 1)
    }

    /** From where to where along the strip [page]'s ink shows: over itself and the page either side. */
    fun inkSpan(page: PlacedPage): IntRange {
        val above = pages.getOrNull(page.index - 1) ?: page
        val below = pages.getOrNull(page.index + 1) ?: page
        return above.top..below.bottom
    }

    /**
     * How far along the strip [page]'s ink from [top] to [bottom] of it has to move to show whole: it
     * doesn't on the pages past its neighbours ([inkSpan]). 0 where it shows, off the strip's ends, and
     * for ink longer than that.
     */
    fun shiftIntoSpan(page: PlacedPage, top: Int, bottom: Int): Int {
        val span = inkSpan(page)
        return when {
            page.index + 1 < pages.lastIndex && bottom > span.last ->
                maxOf(span.last - bottom, span.first - top).coerceAtMost(0)
            page.index > 1 && top < span.first ->
                minOf(span.first - top, span.last - bottom).coerceAtLeast(0)
            else -> 0
        }
    }

    /** The index of the last page that starts at or above [y]; the first page for a [y] above all. */
    private fun lastFrom(y: Double): Int {
        var low = 0
        var high = pages.lastIndex
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (pages[middle].top <= y) low = middle else high = middle - 1
        }
        return low
    }
}
