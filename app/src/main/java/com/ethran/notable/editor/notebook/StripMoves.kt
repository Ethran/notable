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
    val placed = placedPage(pageId)
    val saved = page(pageId).savedScroll
    val zoom = fitZoomFor(fit, layout.areaSeenFrom(placed), size.width)
    val restored = framed(placed, PageViewport(saved, zoom), size)
    return if (placed in restored.visiblePages()) restored else framed(placed, PageViewport(Offset(saved.x, 0f), zoom), size)
}

/** This strip after a turn to page [pageId] from [now]: from the top of that page, at the zoom there is. */
internal fun NotebookStrip.viewTurnedTo(pageId: String, now: StripViewport): StripViewport {
    val placed = placedPage(pageId)
    return framed(placed, PageViewport(Offset(now.viewportOf(placed).scroll.x, 0f), now.viewport.zoom), now.size)
}

/** This strip at [viewport] of page [placed], framed and moved to whole pixels, as it is drawn. */
private fun NotebookStrip.framed(placed: PlacedPage, viewport: PageViewport, size: IntSize): StripViewport {
    val framed = framedOnArea(viewport, layout.areaSeenFrom(placed), size.width, size.height)
    val unrounded = StripViewport(layout, placed, framed, size)
    return StripViewport(layout, placed, unrounded.roundedToPixels(), size)
}
