package com.ethran.notable.editor.notebook

import androidx.compose.ui.unit.IntRect
import com.ethran.notable.data.model.SheetSize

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
 * A notebook's pages in one vertical strip: in their order, each centred on the widest, with no gap
 * between them. Ink may run over from one page onto the next.
 *
 * It only says how far the pages are from each other, in whole page pixels. What a view shows is
 * still given by the viewport of one of the pages ([StripViewport]), so ink keeps its page's
 * coordinates, and they stay as exact at the end of a long notebook as on its first page.
 */
class NotebookLayout(sheets: List<Pair<String, SheetSize>>) {
    init {
        require(sheets.isNotEmpty()) { "A strip needs a page" }
    }

    /** As wide as the widest page. */
    val width: Int = sheets.maxOf { [_, sheet] -> sheet.width }

    val pages: List<PlacedPage> = buildList(sheets.size) {
        var top = 0
        sheets.forEachIndexed { index, [pageId, sheet] ->
            add(PlacedPage(index, pageId, sheet, left = (width - sheet.width) / 2, top = top))
            top += sheet.height
        }
    }

    val height: Int = pages.last().bottom

    private val byId = pages.associateBy { it.pageId }

    /** The page [pageId], or null if the strip doesn't have it. */
    operator fun get(pageId: String): PlacedPage? = byId[pageId]

    /** The whole strip, in [page]'s coordinates: what a view may move over. */
    fun areaSeenFrom(page: PlacedPage) = IntRect(-page.left, -page.top, width - page.left, height - page.top)

    /** What fitting a view to [page] frames, in its coordinates: its sheet's width, all along the strip. */
    fun frameSeenFrom(page: PlacedPage) = IntRect(0, -page.top, page.sheet.width, height - page.top)
}
