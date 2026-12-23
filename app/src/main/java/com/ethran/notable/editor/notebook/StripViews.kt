package com.ethran.notable.editor.notebook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.framedOnArea

// How small a page picked may show, as a part of the zoom that fits it to the view.
private const val LEAST_OF_FIT = 0.5f

/**
 * The views of a [layout], [size] large, that [page] is shown in when it is asked for. Each keeps to the
 * strip as a fit does ([framedOnArea]).
 */
class StripViews(private val layout: NotebookLayout, private val page: PlacedPage, private val size: IntSize) {
    fun at(viewport: PageViewport): StripView =
        asLeft(framedOnArea(viewport, layout.frameFrom(page), size.width, size.height))

    /** The view that had the page at [viewport]: wherever the user had moved it. */
    fun asLeft(viewport: PageViewport) = StripView(layout, page, viewport, size.width, size.height)

    private fun fromTop(x: Float, zoom: Float) = at(PageViewport(Offset(x, 0f), zoom))

    /**
     * The strip opened at the [saved] scroll of the page. If that leaves the page off the screen (saved
     * zoomed out, it can be far above it), the page shows from its top.
     */
    fun opened(saved: Offset, zoom: Float): StripView =
        at(PageViewport(saved, zoom)).takeIf { page in it.pagesBetween() } ?: fromTop(saved.x, zoom)

    /** Turned to the page from the view [now]: from its top, at the zoom there is. */
    fun turned(now: StripView): StripView {
        // Pages are centred on each other.
        val wider = page.sheet.width - now.focus.sheet.width
        return fromTop(now.viewport.scroll.x + wider / 2f, now.viewport.zoom)
    }

    /**
     * Gone to the page from the view [now], to see that page: from its top, fitted at [fitZoom], or
     * smaller at the zoom there is, as long as that shows it large enough.
     */
    fun picked(now: StripView, fitZoom: Float): StripView =
        fromTop(0f, now.viewport.zoom.takeIf { it in fitZoom * LEAST_OF_FIT..fitZoom } ?: fitZoom)
}
