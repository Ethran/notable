package com.ethran.notable.editor.notebook

import androidx.compose.ui.unit.IntRect
import androidx.core.graphics.toRectF
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.drawing.inkBounds
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** A page on the view, and the viewport the view shows it at. */
data class ShownPage(val pageId: String, val viewport: PageViewport) {
    /** [track], drawn on the screen, in this page's coordinates. */
    fun toPage(track: List<SimplePointF>): List<SimplePointF> {
        val [scroll, zoom] = viewport
        return track.map { SimplePointF(it.x / zoom + scroll.x, it.y / zoom + scroll.y) }
    }
}

/**
 * Which pages a view shows, and where, at one moment: a page by itself, or a notebook's strip. Whoever
 * works on ink asks here, and needn't know which of the two it is.
 */
class ShownPages private constructor(
    /** The page the view goes by: its only one, or the one of the strip in focus. */
    val focus: ShownPage,
    private val strip: StripViewport?,
) {
    constructor(pageId: String, viewport: PageViewport) : this(ShownPage(pageId, viewport), strip = null)

    constructor(strip: StripViewport) : this(ShownPage(strip.focus.pageId, strip.viewport), strip)

    /** The page [pageId] of this view, on the screen or not, or null if it isn't of this view. */
    operator fun get(pageId: String): ShownPage? = when {
        pageId == focus.pageId -> focus
        strip == null -> null
        else -> strip.layout[pageId]?.let { strip.shown(it) }
    }

    /** The page at height [y] of the screen, or the nearest. */
    fun pageAt(y: Float): ShownPage = strip?.run { shown(pageAt(y)) } ?: focus

    /** The pages whose ink may show in [area] of the screen: where a tool used there has to look. */
    fun pagesUnder(area: IntRect): List<ShownPage> =
        strip?.run { pagesWithContentBetween(area.top, area.bottom).map { shown(it) } } ?: listOf(focus)

    /** [content] of these pages with each stroke and image on the page it belongs to ([NotebookLayout.assignToPages]). */
    fun assignToPages(content: PageContent): PageContent = strip?.layout?.assignToPages(content) ?: content

    /** [content] of these pages where it is, but all of it in the coordinates of page [pageId], as its. */
    fun inCoordinatesOf(pageId: String, content: PageContent): PageContent = strip?.layout?.run { this[pageId]?.let { inCoordinatesOf(it, content) } } ?: content

    private fun StripViewport.shown(page: PlacedPage) = ShownPage(page.pageId, viewportOf(page))

    /** Where [content] of these pages lies on the screen, not cut to the view; empty if there is none. */
    fun screenAreaOf(content: PageContent): IntRect {
        var left = Float.POSITIVE_INFINITY
        var top = Float.POSITIVE_INFINITY
        var right = Float.NEGATIVE_INFINITY
        var bottom = Float.NEGATIVE_INFINITY
        fun add(pageId: String, itemLeft: Float, itemTop: Float, itemRight: Float, itemBottom: Float) {
            val [scroll, zoom] = this[pageId]?.viewport ?: return
            left = min(left, (itemLeft - scroll.x) * zoom)
            top = min(top, (itemTop - scroll.y) * zoom)
            right = max(right, (itemRight - scroll.x) * zoom)
            bottom = max(bottom, (itemBottom - scroll.y) * zoom)
        }
        for (stroke in content.strokes) {
            val area = inkBounds(stroke).toRectF()
            add(stroke.pageId, area.left, area.top, area.right, area.bottom)
        }
        for (image in content.images) image.run {
            add(pageId, x.toFloat(), y.toFloat(), (x + width).toFloat(), (y + height).toFloat())
        }
        if (left > right) return IntRect.Zero
        // A pixel more: a strip's pages lie on whole pixels, up to half a pixel off their viewports.
        return IntRect(floor(left).toInt(), floor(top).toInt(), ceil(right).toInt(), ceil(bottom).toInt()).inflate(1)
    }
}
