package com.ethran.notable.io

import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.datastore.A4_HEIGHT
import com.ethran.notable.data.datastore.A4_WIDTH
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.PageWithData
import kotlin.math.roundToInt

/** White space right of, and below, an infinite page's content in an export, in page pixels. */
private const val EXPORT_BORDER = 50

/**
 * The (width, height) of [data]'s page in an export, in page pixels. A page with a sheet is its
 * sheet, whatever lies beside it left out. An infinite page is its content, but at least the screen.
 */
fun exportSize(data: PageWithData): Pair<Int, Int> {
    data.page.sheet?.let { return it.width to it.height }
    if (data.strokes.isEmpty() && data.images.isEmpty()) return SCREEN_WIDTH to SCREEN_HEIGHT

    val contentRight = maxOf(
        data.strokes.maxOfOrNull { it.right.toInt() } ?: 0,
        data.images.maxOfOrNull { it.x + it.width } ?: 0,
    )
    val contentBottom = maxOf(
        data.strokes.maxOfOrNull { it.bottom.toInt() } ?: 0,
        data.images.maxOfOrNull { it.y + it.height } ?: 0,
    )
    // No border below the content while the PDF pagination preview is on.
    val bottomBorder = if (GlobalAppSettings.current.visualizePdfPagination) 0 else EXPORT_BORDER

    val width = (contentRight + EXPORT_BORDER).coerceAtLeast(SCREEN_WIDTH)
    val height = (contentBottom + bottomBorder).coerceAtLeast(SCREEN_HEIGHT)
    return width to height
}

/** The scale from page pixels to points of an A4-wide export of a page [width] page pixels wide. */
internal fun exportScale(width: Int): Float = A4_WIDTH.toFloat() / width

/** One PDF page of a page's export: [heightPt] points tall, showing the page from [topPx] (page pixels) down. */
internal data class PdfExportPart(val heightPt: Int, val topPx: Float)

/**
 * The PDF pages that a page [height] page pixels tall makes at [scale]: A4 pages if [paginate], else
 * one page of its whole height, at least a point (a PDF page can't be shorter).
 */
internal fun pdfExportPages(height: Int, scale: Float, paginate: Boolean): List<PdfExportPart> {
    if (!paginate) return listOf(PdfExportPart((height * scale).roundToInt().coerceAtLeast(1), 0f))
    // An A4 page shows A4_HEIGHT / scale page pixels.
    val step = A4_HEIGHT / scale
    return generateSequence(0f) { it + step }
        .takeWhile { it < height }
        .map { PdfExportPart(A4_HEIGHT, it) }
        .toList()
}
