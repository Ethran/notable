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

    /** The height most pages have, or about: a few slides among portrait pages, or a long page, don't change it. */
    val medianHeight: Int = pages.map { it.sheet.height }.sorted()[pages.size / 2]

    private val byId = pages.associateBy { it.pageId }

    /** The page [pageId], or null if the strip doesn't have it. */
    operator fun get(pageId: String): PlacedPage? = byId[pageId]

    /** The whole strip, in [page]'s coordinates: what a view may move over. */
    fun areaSeenFrom(page: PlacedPage) = IntRect(-page.left, -page.top, width - page.left, height - page.top)

    /** What fitting a view to [page] frames, in its coordinates: its sheet's width, all along the strip. */
    fun frameSeenFrom(page: PlacedPage) = IntRect(0, -page.top, page.sheet.width, height - page.top)

    /** From where to where along the strip [page]'s ink shows: on itself, over the page either side, and no further. */
    fun contentSpan(page: PlacedPage): IntRange {
        val above = pages.getOrNull(page.index - 1) ?: page
        val below = pages.getOrNull(page.index + 1) ?: page
        return above.top..below.bottom
    }

    /**
     * [content] with each stroke and image on the page it belongs to: the one at the middle of its height, or the
     * nearest. It stays whole and where it is, and may run over the edge of that page.
     */
    fun assignToPages(content: PageContent) = PageContent(
        content.strokes.map { it.movedTo(pageOf(it.pageId, (it.top + it.bottom) / 2.0)) },
        content.images.map { it.movedTo(pageOf(it.pageId, it.y + it.height / 2.0)) },
    )

    /** [content] where it is, but all of it in the coordinates of [page], as its. */
    fun inCoordinatesOf(page: PlacedPage, content: PageContent) = PageContent(content.strokes.map { it.movedTo(page) }, content.images.map { it.movedTo(page) })

    /** The page that what lies at height [y] of page [pageId] belongs to, or null if that isn't of the strip. */
    private fun pageOf(pageId: String, y: Double): PlacedPage? = this[pageId]?.let { from ->
        pages.lastOrNull { it.top <= from.top + y } ?: pages.first()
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
