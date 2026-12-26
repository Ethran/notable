package com.ethran.notable.editor.canvas

import android.graphics.Color
import androidx.compose.ui.unit.IntRect
import com.ethran.notable.editor.ToolbarUiState
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.utils.ERASER_SWATH_WIDTH
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.penToStroke
import com.onyx.android.sdk.pen.style.StrokeStyle
import kotlin.math.max
import kotlin.math.min

/**
 * How the pen draws and where: all that the firmware is told before the pen comes on. It takes
 * another tool while the pen is on, another [area] only with it off ([RawDrawingController]).
 */
data class PenSetup(
    /** The live ink of the tool in use. */
    val stroke: LiveStroke,
    /** The pen's side-button eraser, for its track. */
    val eraser: Eraser,
    val area: PenArea,
)

/** The firmware's live stroke: its [style] ([StrokeStyle]), [width] in screen pixels and [color]. */
data class LiveStroke(val style: Int, val width: Float, val color: Int)

/** The colour of an eraser's track. */
internal const val ERASER_TRACK_COLOR = Color.BLACK

/** Where the pen works on the view ([limit]) and where it must not ([exclude], the toolbar). */
data class PenArea(val limit: ScreenArea, val exclude: ScreenArea)

/** The live stroke of the tool in use, on a page shown at [zoom]. */
fun ToolbarUiState.liveStroke(zoom: Float): LiveStroke = when (mode) {
    Mode.Draw, Mode.Line ->
        LiveStroke(penToStroke(pen), liveWidth(zoom), activePenSetting.color)

    // The hand eraser leaves the same track as the side button's.
    Mode.Erase ->
        if (eraser.isLasso) LiveStroke(StrokeStyle.DASH, 3f, ERASER_TRACK_COLOR)
        else LiveStroke(StrokeStyle.SOFT_ERASER, ERASER_SWATH_WIDTH, ERASER_TRACK_COLOR)

    Mode.Select -> LiveStroke(penToStroke(Pen.BALLPEN), 3f, Color.GRAY)
}

/** The width to ask of the firmware, so that a stroke is as wide while it is written as once finished. */
fun ToolbarUiState.liveWidth(zoom: Float): Float {
    // These two draw about 3 px wider than asked: of the screen while writing, of the page once
    // finished. The other pens are as wide as asked, or a multiple of it.
    val extra = when (pen) {
        Pen.FOUNTAIN, Pen.CHARCOAL -> 3f
        else -> 0f
    }
    return ((activePenSetting.strokeSize + extra) * zoom - extra).coerceAtLeast(0.1f)
}

/**
 * Where the pen works on a view of [width] by [height]: on [writable] (the sheet's area, or the
 * whole view), but not on the toolbar, [toolbarHeight] tall at the top or the bottom (0: closed).
 */
fun penArea(width: Int, height: Int, writable: IntRect, toolbarHeight: Int, toolbarOnTop: Boolean): PenArea {
    val top = if (toolbarOnTop) toolbarHeight else 0
    val bottom = if (toolbarOnTop) height else height - toolbarHeight
    return PenArea(
        limit = ScreenArea(writable.left, max(writable.top, top), writable.right, min(writable.bottom, bottom)),
        exclude = if (toolbarOnTop) ScreenArea(0, 0, width, top) else ScreenArea(0, bottom, width, height),
    )
}
