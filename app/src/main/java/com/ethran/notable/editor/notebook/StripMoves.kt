package com.ethran.notable.editor.notebook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.fitZoomFor
import com.ethran.notable.editor.framedOnArea

/**
 * This strip opened at page [pageId] in a view of [size], with [fit] in force: where the page was saved. If that leaves it
 * off the screen, as it can if it was saved at another zoom, it shows from its top.
 */
internal fun NotebookStrip.viewOpenedAt(pageId: String, fit: FitMode, size: IntSize): StripViewport {
    val page = placedPage(pageId)
    val saved = page(pageId).savedScroll
    val zoom = fitZoomFor(fit, layout.areaSeenFrom(page), size.width)
    val there = framed(page, PageViewport(saved, zoom), size)
    return if (page in there.visiblePages()) there else framed(page, PageViewport(Offset(saved.x, 0f), zoom), size)
}

/** This strip after a turn to page [pageId] from [now]: from the top of that page, at the zoom there is. */
internal fun NotebookStrip.viewTurnedTo(pageId: String, now: StripViewport): StripViewport {
    val page = placedPage(pageId)
    return framed(page, PageViewport(Offset(now.viewportOf(page).scroll.x, 0f), now.viewport.zoom), now.size)
}

private fun NotebookStrip.framed(page: PlacedPage, viewport: PageViewport, size: IntSize) =
    StripViewport(layout, page, framedOnArea(viewport, layout.areaSeenFrom(page), size.width, size.height), size)
