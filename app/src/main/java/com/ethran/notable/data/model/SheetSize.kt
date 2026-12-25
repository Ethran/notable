package com.ethran.notable.data.model

import androidx.room.ColumnInfo
import kotlin.math.roundToInt

/** Whether a page ends at its sheet's height or goes on down. */
enum class SheetLayout {
    /** A single page: the page ends at the sheet's bottom. */
    PAGED,

    /** A continuous page: it goes on down, a page break every sheet height. */
    ENDLESS,
}

/**
 * The size of a page's sheet, in page pixels: the units strokes and images are stored in. It is
 * fixed when the page is created, so the sheet is the same on every device. A page without one is
 * an infinite canvas.
 *
 * A notebook can mix both: pages from before sheets, pages added by an app version without them,
 * quick pages moved in. A sheet is never invented for an infinite page, and a continuous (multi-page)
 * layout applies only when every page has a sheet; otherwise the notebook uses the single-page view.
 *
 * Embedded with a prefix, so its columns are `<prefix>Width`, `<prefix>Height` and
 * `<prefix>Layout`.
 */
data class SheetSize(
    @ColumnInfo(name = "Width") val width: Int,
    @ColumnInfo(name = "Height") val height: Int,
    /** Null is [SheetLayout.PAGED] (sheets from before layouts); nullable so an infinite page reads back without a sheet. */
    @ColumnInfo(name = "Layout") val layout: SheetLayout? = null,
) {
    /** Whether this can be a page's sheet: each side at least a pixel and at most [MAX_SIDE]. */
    val isValid: Boolean
        get() = width in 1..MAX_SIDE && height in 1..MAX_SIDE

    val isEndless: Boolean
        get() = layout == SheetLayout.ENDLESS

    companion object {
        /** The longest side a sheet may have, in page pixels; a longer one is corrupt. */
        const val MAX_SIDE = 20_000

        /**
         * The sheet for paper [paperWidth] x [paperHeight] (any unit, only the proportions count),
         * as wide as the screen held the paper's way: its short side for upright paper, its long side
         * for wide paper.
         */
        fun ofPaper(paperWidth: Int, paperHeight: Int, screenWidth: Int, screenHeight: Int): SheetSize {
            val width =
                if (paperWidth > paperHeight) maxOf(screenWidth, screenHeight)
                else minOf(screenWidth, screenHeight)
            return SheetSize(width, (width.toFloat() * paperHeight / paperWidth).roundToInt())
        }
    }
}
