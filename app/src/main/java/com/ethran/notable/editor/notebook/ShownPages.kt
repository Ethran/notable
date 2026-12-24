package com.ethran.notable.editor.notebook

import androidx.compose.ui.unit.IntRect
import com.ethran.notable.data.Ink
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.PageViewport
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** A page on the view, and the viewport the view shows it at. */
data class ShownPage(val pageId: String, val viewport: PageViewport) {
    /** [track], drawn on the screen, in this page's coordinates. */
    fun toPage(track: List<SimplePointF>): List<SimplePointF> {
        val (scroll, zoom) = viewport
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
    private val strip: StripView?,
    private val beside: Boolean,
) {
    constructor(pageId: String, viewport: PageViewport) : this(ShownPage(pageId, viewport), strip = null, beside = true)

    /** The pages of [strip], whose ink shows [beside] their sheets too or not. */
    constructor(strip: StripView, beside: Boolean) :
        this(ShownPage(strip.focus.pageId, strip.viewport), strip, beside)

    /** The page [pageId] of this view, on the screen or not, or null if it isn't of this view. */
    operator fun get(pageId: String): ShownPage? = when {
        pageId == focus.pageId -> focus
        strip == null -> null
        else -> strip.layout[pageId]?.let { strip.shown(it) }
    }

    /** The page at height [y] of the screen, or the nearest. */
    fun at(y: Float): ShownPage = strip?.run { shown(pageAt(y)) } ?: focus

    /** The pages whose ink may show in [area] of the screen: where a tool used there has to look. */
    fun under(area: IntRect): List<ShownPage> = strip?.run {
        pagesReaching(area.top, area.bottom).filter { inkArea(it, beside).overlaps(area) }.map { shown(it) }
    } ?: listOf(focus)

    /** [ink] of these pages with each stroke and image on the page it belongs to ([NotebookLayout.placed]). */
    fun placed(ink: Ink): Ink = strip?.layout?.placed(ink) ?: ink

    /** [ink] of these pages where it is, but all of it in the coordinates of page [pageId], as its. */
    fun onto(pageId: String, ink: Ink): Ink = strip?.layout?.run { this[pageId]?.let { onto(it, ink) } } ?: ink

    private fun StripView.shown(page: PlacedPage) = ShownPage(page.pageId, viewportOf(page))

    /** Where [ink] of these pages lies on the screen, not cut to the view; empty if there is none. */
    fun areaOf(ink: Ink): IntRect {
        var left = Float.POSITIVE_INFINITY
        var top = Float.POSITIVE_INFINITY
        var right = Float.NEGATIVE_INFINITY
        var bottom = Float.NEGATIVE_INFINITY
        fun add(pageId: String, itemLeft: Float, itemTop: Float, itemRight: Float, itemBottom: Float) {
            val (scroll, zoom) = this[pageId]?.viewport ?: return
            left = min(left, (itemLeft - scroll.x) * zoom)
            top = min(top, (itemTop - scroll.y) * zoom)
            right = max(right, (itemRight - scroll.x) * zoom)
            bottom = max(bottom, (itemBottom - scroll.y) * zoom)
        }
        for (stroke in ink.strokes) add(stroke.pageId, stroke.left, stroke.top, stroke.right, stroke.bottom)
        for (image in ink.images) image.run {
            add(pageId, x.toFloat(), y.toFloat(), (x + width).toFloat(), (y + height).toFloat())
        }
        if (left > right) return IntRect.Zero
        // A pixel more: a strip's pages lie on whole pixels, up to half a pixel off their viewports.
        return IntRect(floor(left).toInt(), floor(top).toInt(), ceil(right).toInt(), ceil(bottom).toInt()).inflate(1)
    }
}
