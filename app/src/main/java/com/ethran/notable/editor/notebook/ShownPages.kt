package com.ethran.notable.editor.notebook

import androidx.compose.ui.unit.IntRect
import com.ethran.notable.data.Ink
import com.ethran.notable.editor.PageViewport
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** A page on the view, and the viewport the view shows it at. */
data class ShownPage(val pageId: String, val viewport: PageViewport)

/**
 * Which pages a view shows, and where, at one moment: a page by itself, or a notebook's strip. Whoever
 * works on ink asks here, and needn't know which of the two it is.
 */
class ShownPages private constructor(
    /** The page the view goes by: its only one, or the one of the strip in focus. */
    val focus: ShownPage,
    private val strip: StripView?,
) {
    constructor(pageId: String, viewport: PageViewport) : this(ShownPage(pageId, viewport), strip = null)

    constructor(strip: StripView) : this(ShownPage(strip.focus.pageId, strip.viewport), strip)

    /** The page [pageId] of this view, on the screen or not, or null if it isn't of this view. */
    operator fun get(pageId: String): ShownPage? = when {
        pageId == focus.pageId -> focus
        strip == null -> null
        else -> strip.layout[pageId]?.let { ShownPage(pageId, strip.viewportOf(it)) }
    }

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
