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
    companion object {
        /**
         * The sheet for paper [paperWidth] x [paperHeight] (any unit, only the proportions count),
         * as wide as the screen held the paper's way: its short side for upright paper, its long side
         * for wide paper.
         */
        fun ofPaper(paperWidth: Float, paperHeight: Float, screenWidth: Int, screenHeight: Int): SheetSize {
            val width =
                if (paperWidth > paperHeight) maxOf(screenWidth, screenHeight)
                else minOf(screenWidth, screenHeight)
            return SheetSize(width, (width * paperHeight / paperWidth).roundToInt())
        }
    }
}
