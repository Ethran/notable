package com.ethran.notable.editor.canvas

import android.graphics.Rect
import com.ethran.notable.data.db.StrokePoint

/** What a pen did from touching the screen to leaving it, whichever pen it was. */
class PenTrack(
    /** On the screen, not on the page. */
    val points: List<StrokePoint>,
    /** When the pen touched the screen and when it left, in milliseconds of one clock. */
    val startTime: Long,
    val endTime: Long,
    /** The showing of a page it was made on ([com.ethran.notable.editor.PageView.currentShowing]). */
    val showing: Long,
    /** Where its live ink is on the screen. */
    val inkArea: Rect,
)
