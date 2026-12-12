package com.ethran.notable.data.model

import androidx.room.ColumnInfo
import kotlin.math.roundToInt

/**
 * The size of a page's sheet, in page pixels: the units strokes and images are stored in. It is
 * fixed when the page is created, so the sheet is the same on every device. A page without one is
 * an infinite canvas.
 *
 * A notebook can mix both: pages from before sheets, pages added by an app version without them,
 * quick pages moved in. A sheet is never invented for an infinite page, and a continuous (multi-page)
 * layout applies only when every page has a sheet; otherwise the notebook uses the single-page view.
 *
 * Embedded with a prefix, so its columns are `<prefix>Width` and `<prefix>Height`.
 */
data class SheetSize(
    @ColumnInfo(name = "Width") val width: Int,
    @ColumnInfo(name = "Height") val height: Int,
) {
    /** Whether this can be a page's sheet: each side at least a pixel and at most [MAX_SIDE]. */
    val isValid: Boolean
        get() = width in 1..MAX_SIDE && height in 1..MAX_SIDE

    // TODO: dead code for now, preparatory work for the endless sheet PR https://github.com/Ethran/notable/pull/420
    /** Whether the page goes on down past the sheet's height; none does until sheets get a layout. */
    val isEndless: Boolean
        get() = false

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
