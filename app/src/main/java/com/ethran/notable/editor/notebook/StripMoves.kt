package com.ethran.notable.editor.notebook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.editor.PageMove
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.fitZoomFor
import com.ethran.notable.editor.fittedToArea
import com.ethran.notable.editor.framedOnArea

/**
 * Where a request for a page takes a view of [size], with [fit] in force, on [strip]. A page is framed as a fit
 * does it ([framedOnArea]).
 */
internal class StripMoves(private val strip: NotebookStrip, private val fit: FitMode, private val size: IntSize) {
    /**
     * The strip as it shows once page [pageId] is asked for by [move]. [now] is how it shows until then, or null if it
     * doesn't, and [before] how it did when QuickNav was opened.
     */
    fun viewportFor(pageId: String, move: PageMove, now: StripViewport?, before: StripViewport?): StripViewport {
        val kept = when (move) {
            PageMove.STAY -> now
            PageMove.RETURN -> before?.takeIf { it.focus.pageId == pageId && IntSize(it.width, it.height) == size }
            else -> null
        }
        val page = strip.placedPage(pageId)
        return kept?.let(::viewAsLeft) ?: when {
            now == null -> viewOpenedAt(page)
            move.setsView -> fromTop(page, x = 0f, fitZoom(page))
            else -> viewTurnedTo(page, now)
        }
    }

    /** As [view] was, as far as the strip still goes. Null if the page that had the focus there is gone. */
    private fun viewAsLeft(view: StripViewport): StripViewport? = strip.layout[view.focus.pageId]?.let {
        shown(it, fittedToArea(view.viewport, strip.layout.areaFrom(it), size.width, size.height))
    }

    /**
     * Where [page] was saved. If that leaves it off the screen (saved zoomed out, it can be far above it), it shows
     * from its top.
     */
    private fun viewOpenedAt(page: PlacedPage): StripViewport {
        val saved = strip.page(page.pageId).savedScroll
        val zoom = fitZoom(page)
        val there = framed(page, PageViewport(saved, zoom))
        return if (page in there.pagesBetween()) there else fromTop(page, saved.x, zoom)
    }

    /** From the top of [page], at the zoom there is. */
    private fun viewTurnedTo(page: PlacedPage, now: StripViewport): StripViewport {
        // Pages are centred on each other.
        val wider = page.sheet.width - now.focus.sheet.width
        return fromTop(page, now.viewport.scroll.x + wider / 2f, now.viewport.zoom)
    }

    private fun fromTop(page: PlacedPage, x: Float, zoom: Float) = framed(page, PageViewport(Offset(x, 0f), zoom))

    private fun framed(page: PlacedPage, viewport: PageViewport) =
        shown(page, framedOnArea(viewport, strip.layout.frameFrom(page), size.width, size.height))

    private fun shown(page: PlacedPage, viewport: PageViewport) =
        StripViewport(strip.layout, page, viewport, size.width, size.height)

    private fun fitZoom(page: PlacedPage) = fitZoomFor(fit, page.sheet, size.width)
}
