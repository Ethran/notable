package com.ethran.notable.io

import com.ethran.notable.data.datastore.A4_HEIGHT
import com.ethran.notable.data.datastore.A4_WIDTH
import com.ethran.notable.data.db.PageWithData
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.screenLongSide
import com.ethran.notable.screenShortSide
import kotlin.math.ceil
import kotlin.math.roundToInt

/** White space right of, and below, an infinite page's content in an export, in page pixels. */
private const val EXPORT_BORDER = 50

/**
 * The (width, height) of [data]'s page in an export, in page pixels. A page with a sheet is its
 * sheet, whatever lies beside it left out; an endless one, as many sheets as its content needs. An
 * infinite page is its content, but at least the screen held upright: it does not change as the
 * device turns, and its ink is never cut off.
 */
fun exportSize(data: PageWithData): Pair<Int, Int> {
    data.page.sheet?.let { sheet ->
        val sheets = if (sheet.isEndless) sheetCount(sheet, contentBottomOnSheet(data, sheet)) else 1
        return sheet.width to sheets * sheet.height
    }
    val contentRight = maxOf(
        data.strokes.maxOfOrNull { ceil(it.right).toInt() } ?: 0,
        data.images.maxOfOrNull { it.x + it.width } ?: 0,
    )
    val width = (contentRight + EXPORT_BORDER).coerceAtLeast(screenShortSide)
    val height = (contentBottom(data) + EXPORT_BORDER).coerceAtLeast(screenLongSide)
    return width to height
}

/** How far down [data]'s strokes and images reach, in page pixels, rounded up so no fraction is cut. */
internal fun contentBottom(data: PageWithData): Int = maxOf(
    data.strokes.maxOfOrNull { ceil(it.bottom).toInt() } ?: 0,
    data.images.maxOfOrNull { it.y + it.height } ?: 0,
)

/** How far down [data]'s content reaches on [sheet]; ink beside it is left out. */
internal fun contentBottomOnSheet(data: PageWithData, sheet: SheetSize): Int = maxOf(
    data.strokes.filter { it.right > 0 && it.left < sheet.width }.maxOfOrNull { ceil(it.bottom).toInt() } ?: 0,
    data.images.filter { it.x + it.width > 0 && it.x < sheet.width }.maxOfOrNull { it.y + it.height } ?: 0,
)

/** How many sheets, one below the other, reach [contentBottom]; at least one. */
internal fun sheetCount(sheet: SheetSize, contentBottom: Int): Int =
    ceil(contentBottom.toFloat() / sheet.height).toInt().coerceAtLeast(1)

/**
 * The scale from page pixels to points of an A4-wide export (PDF, .xopp) of a page [width] page
 * pixels wide ([exportSize]).
 */
internal fun exportScale(width: Int): Float = A4_WIDTH.toFloat() / width

/** One PDF page of a page's export: [heightPt] points tall, showing the page from [topPx] (page pixels) down. */
internal data class PdfExportPart(val heightPt: Int, val topPx: Float)

/**
 * A page [width] x [height] page pixels as one A4-wide PDF page: its height scaled, at least a point
 * (a PDF page can't be shorter).
 */
internal fun onePdfPage(width: Int, height: Int): PdfExportPart =
    PdfExportPart((height * exportScale(width)).roundToInt().coerceAtLeast(1), 0f)

/**
 * The A4 pages holding a page's content down to [contentBottom], the page [width] page pixels
 * spanning A4's width; at least one. Only the content counts: neither the border below it nor a
 * screen taller than A4 starts a blank page.
 */
internal fun a4PdfPages(width: Int, contentBottom: Int): List<PdfExportPart> {
    // An A4 page shows this many page pixels.
    val step = A4_HEIGHT / exportScale(width)
    val pages = ceil(contentBottom / step).toInt().coerceAtLeast(1)
    return List(pages) { PdfExportPart(A4_HEIGHT, it * step) }
}

/** One A4-wide PDF page per sheet of an endless [sheet], down to [contentBottom]. */
internal fun sheetPdfPages(sheet: SheetSize, contentBottom: Int): List<PdfExportPart> {
    val heightPt = (sheet.height * exportScale(sheet.width)).roundToInt().coerceAtLeast(1)
    return List(sheetCount(sheet, contentBottom)) { PdfExportPart(heightPt, it * sheet.height.toFloat()) }
}
