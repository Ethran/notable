package com.ethran.notable.editor.notebook

import androidx.compose.ui.unit.IntRect
import com.ethran.notable.editor.PageViewport

/** A page that a view shows, and the [viewport] it shows it at. */
data class ShownPage(val pageId: String, val viewport: PageViewport)

/**
 * Which pages a view shows, and where, at one moment: a page by itself, or a notebook's strip. Whoever
 * works on ink asks here, and needn't know which of the two it is.
 */
class ShownPages private constructor(private val focus: ShownPage, private val strip: StripViewport?) {
    /** A page by itself. */
    constructor(pageId: String, viewport: PageViewport) : this(ShownPage(pageId, viewport), strip = null)

    /** All pages of a strip, on the screen or not. */
    constructor(strip: StripViewport) : this(ShownPage(strip.focus.pageId, strip.viewport), strip)

    /** The page [pageId], on the screen or not, or null if this view doesn't have it. */
    operator fun get(pageId: String): ShownPage? =
        if (pageId == focus.pageId) focus else strip?.layout?.get(pageId)?.let(strip::shown)

    /** The page at height [y] of the screen, or the nearest. */
    fun pageAt(y: Float): ShownPage = strip?.run { shown(pageAt(y)) } ?: focus

    /** The pages whose ink may show in [area] of the screen: where a tool used there has to look. */
    fun pagesToCheck(area: IntRect): List<ShownPage> =
        strip?.run { pagesToDraw(area.top, area.bottom).map(::shown) } ?: listOf(focus)
}

private fun StripViewport.shown(page: PlacedPage) = ShownPage(page.pageId, viewportOf(page))
