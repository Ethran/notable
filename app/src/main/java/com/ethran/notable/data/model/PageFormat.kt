package com.ethran.notable.data.model

import androidx.annotation.StringRes
import com.ethran.notable.R
import kotlin.math.abs
import kotlin.math.roundToInt

private const val POINTS_PER_INCH = 72f

/** The sheet presets a notebook can be created with, by paper size in PDF points, upright. */
enum class PageFormat(val width: Int, val height: Int, @StringRes val displayNameId: Int) {
    INFINITE(0, 0, R.string.page_format_infinite),

    // ISO 216
    A3(842, 1191, R.string.page_format_a3),
    A4(595, 842, R.string.page_format_a4),
    A5(420, 595, R.string.page_format_a5),
    A6(298, 420, R.string.page_format_a6),

    // ANSI
    LETTER(612, 792, R.string.page_format_letter),
    LEGAL(612, 1008, R.string.page_format_legal),
    TABLOID(792, 1224, R.string.page_format_tabloid);

    /** This paper at real size on a screen of [xdpi], in page pixels; null for [INFINITE]. */
    fun sheetSize(xdpi: Float): SheetSize? {
        if (this == INFINITE) return null
        return SheetSize(toPixels(width, xdpi), toPixels(height, xdpi))
    }

    companion object {
        /** The preset whose real size on a screen of [xdpi] is [sheet], to a pixel; null if none. */
        fun matching(sheet: SheetSize, xdpi: Float): PageFormat? = entries.firstOrNull { format ->
            format.sheetSize(xdpi)?.let { abs(it.width - sheet.width) <= 1 && abs(it.height - sheet.height) <= 1 } == true
        }

        private fun toPixels(points: Int, xdpi: Float): Int = (points * xdpi / POINTS_PER_INCH).roundToInt()
    }
}
