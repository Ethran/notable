package com.ethran.notable.io

import com.ethran.notable.data.datastore.A4_HEIGHT
import com.ethran.notable.data.datastore.A4_WIDTH
import com.ethran.notable.data.db.PageWithData
import com.ethran.notable.screenLongSide
import com.ethran.notable.screenShortSide
import kotlin.math.ceil
import kotlin.math.roundToInt

/** White space right of, and below, an infinite page's content in an export, in page pixels. */
private const val EXPORT_BORDER = 50

/**
 * The (width, height) of [data]'s page in an export, in page pixels. A page with a sheet is its
 * sheet, whatever lies beside it left out. An infinite page is its content, but at least the screen
 * held upright: it does not change as the device turns, and its ink is never cut off.
 */
fun exportSize(data: PageWithData): Pair<Int, Int> {
    data.page.sheet?.let { return it.width to it.height }

    val contentRight = maxOf(
        data.strokes.maxOfOrNull { it.right.toInt() } ?: 0,
        data.images.maxOfOrNull { it.x + it.width } ?: 0,
    )
    val contentBottom = maxOf(
        data.strokes.maxOfOrNull { it.bottom.toInt() } ?: 0,
        data.images.maxOfOrNull { it.y + it.height } ?: 0,
    )
    val width = (contentRight + EXPORT_BORDER).coerceAtLeast(screenShortSide)
    val height = (contentBottom + EXPORT_BORDER).coerceAtLeast(screenLongSide)
    return width to height
}

/**
 * The scale from page pixels to points of an A4-wide export (PDF, .xopp) of a page [width] page
 * pixels wide ([exportSize]).
 */
internal fun exportScale(width: Int): Float = A4_WIDTH.toFloat() / width

/** One PDF page of a page's export: [heightPt] points tall, showing the page from [topPx] (page pixels) down. */
internal data class PdfExportPart(val heightPt: Int, val topPx: Float)

/**
 * The PDF pages of a page [height] page pixels tall, [width] of them spanning A4's width: A4 pages
 * if [paginate], else one page of its whole height, at least a point (a PDF page can't be shorter).
 */
internal fun pdfExportPages(width: Int, height: Int, paginate: Boolean): List<PdfExportPart> {
    val scale = exportScale(width)
    if (!paginate) return listOf(PdfExportPart((height * scale).roundToInt().coerceAtLeast(1), 0f))
    // An A4 page shows this many page pixels. The border below the content starts no page of its own.
    val step = A4_HEIGHT / scale
    val pages = ceil((height - EXPORT_BORDER) / step).toInt().coerceAtLeast(1)
    return List(pages) { PdfExportPart(A4_HEIGHT, it * step) }
}
