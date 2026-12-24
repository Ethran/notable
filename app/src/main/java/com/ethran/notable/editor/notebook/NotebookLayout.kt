package com.ethran.notable.editor.notebook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import com.ethran.notable.data.Ink
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.utils.offsetImage
import com.ethran.notable.editor.utils.offsetStroke

/** The desk between two pages of a strip, in page pixels. */
const val PAGE_GAP = 40

// Once more pages than this fit on the screen, they are too small to work on, and too many to load.
private const val MOST_PAGES = 8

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
 * still given by the viewport of one of the pages ([StripViewport]), so ink keeps its page's
 * coordinates, and they stay as exact at the end of a long notebook as on its first page.
 */
class NotebookLayout(sheets: List<Pair<String, SheetSize>>, gap: Int = PAGE_GAP) {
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

    /**
     * The height of [MOST_PAGES] pages in a row where they are lowest, as slides among portrait pages are. A strip
     * of fewer pages counts as if it went on like that.
     */
    val heightOfMost: Double =
        if (pages.size < MOST_PAGES) height.toDouble() * MOST_PAGES / pages.size
        else (MOST_PAGES - 1..pages.lastIndex).minOf { pages[it].bottom - pages[it - MOST_PAGES + 1].top }.toDouble()

    private val byId = pages.associateBy { it.pageId }

    /** The page [pageId], or null if the strip doesn't have it. */
    operator fun get(pageId: String): PlacedPage? = byId[pageId]

    /** The whole strip, in [page]'s coordinates: what a view may move over. */
    fun areaFrom(page: PlacedPage) = IntRect(-page.left, -page.top, width - page.left, height - page.top)

    /** What fitting a view to [page] frames, in its coordinates: its sheet's width, all along the strip. */
    fun frameFrom(page: PlacedPage) = IntRect(0, -page.top, page.sheet.width, height - page.top)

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
     * The pages whose ink may lie between [top] and [bottom] of the strip: those there, and their
     * neighbours, whose ink may run over onto them ([inkSpan]).
     */
    fun pagesReaching(top: Double, bottom: Double): List<PlacedPage> {
        val first = (lastFrom(top) - 1).coerceAtLeast(0)
        val last = (lastFrom(bottom) + 1).coerceAtMost(pages.lastIndex)
        return pages.subList(first, last + 1)
    }

    /** From where to where along the strip [page]'s ink shows: on itself, over the page either side, and no further. */
    fun inkSpan(page: PlacedPage): IntRange {
        val above = pages.getOrNull(page.index - 1) ?: page
        val below = pages.getOrNull(page.index + 1) ?: page
        return above.top..below.bottom
    }

    /**
     * [ink] with each stroke and image on the page it belongs to: the one at the middle of its height, or the
     * nearest. It stays whole and where it is, and may run over the edge of that page.
     */
    fun placed(ink: Ink) = Ink(
        ink.strokes.map { it.onto(pageOf(it.pageId, (it.top + it.bottom) / 2.0)) },
        ink.images.map { it.onto(pageOf(it.pageId, it.y + it.height / 2.0)) },
    )

    /** [ink] where it is, but all of it in the coordinates of [page], as its. */
    fun onto(page: PlacedPage, ink: Ink) = Ink(ink.strokes.map { it.onto(page) }, ink.images.map { it.onto(page) })

    /** The page that what lies at height [y] of page [pageId] belongs to, or null if that isn't of the strip. */
    private fun pageOf(pageId: String, y: Double): PlacedPage? = this[pageId]?.let { pageAt(it.top + y) }

    private fun Stroke.onto(page: PlacedPage?): Stroke {
        val apart = apart(pageId, page ?: return this) ?: return this
        return offsetStroke(this, apart).copy(pageId = page.pageId)
    }

    private fun Image.onto(page: PlacedPage?): Image {
        val apart = apart(pageId, page ?: return this) ?: return this
        return offsetImage(this, apart).copy(pageId = page.pageId)
    }

    /** What to add to page [from]'s coordinates for those of [to]; null if they are one page, or [from] isn't of the strip. */
    private fun apart(from: String, to: PlacedPage): Offset? = this[from]?.takeIf { it != to }
        ?.let { Offset((it.left - to.left).toFloat(), (it.top - to.top).toFloat()) }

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
