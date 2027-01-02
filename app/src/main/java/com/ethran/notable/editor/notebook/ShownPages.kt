package com.ethran.notable.editor.notebook

import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.drawing.contentBounds

/** A page that a view shows, its [sheet] (null for an infinite page) and the [viewport] the view shows it at. */
data class ShownPage(val pageId: String, val viewport: PageViewport, val sheet: SheetSize?) {
    /** [track], drawn on the screen, in this page's coordinates. */
    fun toPage(track: List<SimplePointF>): List<SimplePointF> =
        track.map { point -> viewport.toPage(Offset(point.x, point.y)).let { SimplePointF(it.x, it.y) } }
}

/**
 * Which pages a view shows, and where, at one moment: a page by itself, or a notebook's strip. Whoever
 * works on ink asks here, and needn't know which of the two it is.
 */
class ShownPages private constructor(private val focus: ShownPage, private val strip: StripViewport?) {
    /** A page by itself. */
    constructor(pageId: String, viewport: PageViewport, sheet: SheetSize?) : this(ShownPage(pageId, viewport, sheet), strip = null)

    /** All pages of a strip, on the screen or not. */
    constructor(strip: StripViewport) : this(strip.shown(strip.focus), strip)

    /** The page [pageId], on the screen or not, or null if this view doesn't have it. */
    operator fun get(pageId: String): ShownPage? =
        if (pageId == focus.pageId) focus else strip?.layout?.get(pageId)?.let(strip::shown)

    /** The page at height [y] of the screen, or the nearest. */
    fun pageAt(y: Float): ShownPage = strip?.run { shown(pageAt(y)) } ?: focus

    /** The pages whose ink may show in [area] of the screen: where a tool used there has to look. */
    fun pagesToCheck(area: IntRect): List<ShownPage> =
        strip?.run { pagesToDraw(area.top, area.bottom).map(::shown) } ?: listOf(focus)

    /** [content] of these pages with each stroke and image on the page it belongs to ([NotebookLayout.assignToPages]). */
    fun assignToPages(content: PageContent): PageContent = strip?.layout?.assignToPages(content) ?: content

    /** [content] of these pages where it is, but all of it in the coordinates of page [pageId], as its. */
    fun inCoordinatesOf(pageId: String, content: PageContent): PageContent =
        strip?.layout?.run { this[pageId]?.let { inCoordinatesOf(it, content) } } ?: content

    /** Where [content] of these pages lies on the screen, not cut to the view; empty if there is none. */
    fun screenAreaOf(content: PageContent): Rect {
        val area = Rect()
        for (pageId in content.pageIds) this[pageId]?.run { area.union(viewport.toScreen(contentBounds(content.onPage(pageId)))) }
        // A strip's pages are drawn on whole pixels, up to half a pixel off their viewports.
        if (strip != null && !area.isEmpty) area.inset(-1, -1)
        return area
    }
}

private fun StripViewport.shown(page: PlacedPage) = ShownPage(page.pageId, viewportOf(page), page.sheet)
