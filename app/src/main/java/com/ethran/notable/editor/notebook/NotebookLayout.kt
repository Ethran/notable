package com.ethran.notable.editor.notebook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.utils.offsetImage
import com.ethran.notable.editor.utils.offsetStroke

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

    /**
     * [content] with each stroke on the page it begins on, and each image on the page its top is on: the nearest, if that
     * is beyond the strip. All stays whole and where it is, and may run over the edge of its page.
     */
    fun assignToPages(content: PageContent) = PageContent(
        content.strokes.map { it.movedTo(pageOf(it.pageId, if (it.points.isEmpty()) it.top else it.points.y(0))) },
        content.images.map { it.movedTo(pageOf(it.pageId, it.y.toFloat())) },
    )

    /** [content] where it is, but all of it in the coordinates of [page], as its. */
    fun inCoordinatesOf(page: PlacedPage, content: PageContent) =
        PageContent(content.strokes.map { it.movedTo(page) }, content.images.map { it.movedTo(page) })

    /** The page at height [y] of page [pageId], or null if that isn't of the strip. */
    private fun pageOf(pageId: String, y: Float): PlacedPage? = this[pageId]?.let { from ->
        pages.lastOrNull { it.top <= from.top + y.toDouble() } ?: pages.first()
    }

    private fun Stroke.movedTo(page: PlacedPage?): Stroke {
        val offset = offsetBetween(pageId, page ?: return this) ?: return this
        return offsetStroke(this, offset).copy(pageId = page.pageId)
    }

    private fun Image.movedTo(page: PlacedPage?): Image {
        val offset = offsetBetween(pageId, page ?: return this) ?: return this
        return offsetImage(this, offset).copy(pageId = page.pageId)
    }

    /** What to add to page [from]'s coordinates for those of [to]; null if they are one page, or [from] isn't of the strip. */
    private fun offsetBetween(from: String, to: PlacedPage): Offset? = this[from]?.takeIf { it != to }
        ?.let { Offset((it.left - to.left).toFloat(), (it.top - to.top).toFloat()) }
}
