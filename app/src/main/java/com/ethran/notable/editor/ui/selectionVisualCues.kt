package com.ethran.notable.editor.ui

import android.graphics.Rect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toComposeRect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set

/**
 * A grey made of black dots, for what shows while fast refresh is on. That knows only black and white,
 * and turns a real grey into dots which repeat in step with the colour filters over a colour screen, so
 * that some colours light up. These cover one pixel of every seven, which is in step with no filter,
 * and darken all colours alike.
 */
private val evenGrey: Brush = run {
    val tile = createBitmap(7, 7)
    for (y in 0 until 7) for (x in 0 until 7) {
        if ((x + 4 * y) % 7 == 0) tile[x, y] = android.graphics.Color.BLACK
    }
    ShaderBrush(ImageShader(tile.asImageBitmap(), TileMode.Repeated, TileMode.Repeated))
}

/** The cross where a finger holds to select, and the rectangle it drags from there. */
@Composable
fun SelectionVisualCues(crossPosition: IntOffset?, rectangleBounds: Rect?) {
    // Box for showing visual cues for selection
    // separated from pointerInput box, as it has to be on top of everything.
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .fillMaxHeight()
            .zIndex(1f)
    )
    {
        val density = LocalDensity.current
        // Draw cross where finger is touching
        DrawCross(crossPosition, density)
        // Draw the rectangle while dragging
        DrawRectangle(rectangleBounds)
    }
}


@Composable
private fun DrawRectangle(rectangleBounds: Rect?) {
    val bounds = rectangleBounds?.toComposeRect() ?: return
    // Drawn over the whole screen, so that the dots of the grey stay in place while the rectangle grows.
    Canvas(Modifier.fillMaxSize()) {
        drawRect(evenGrey, bounds.topLeft, bounds.size)
        // Whole pixels: a line that covers a part of a pixel has grey edges.
        drawRect(Color.Black, bounds.topLeft, bounds.size, style = Stroke(2f))
    }
}

@Composable
private fun DrawCross(crossPosition: IntOffset?, density: Density) {

    // Draw cross where finger is touching
    crossPosition?.let { pos ->
        val crossSizePx = with(density) { 100.dp.toPx() }
        Box(
            Modifier
                .offset {
                    IntOffset(
                        pos.x - (crossSizePx / 2).toInt(),
                        pos.y
                    )
                } // Horizontal bar centered
                .size(width = 100.dp, height = 2.dp)
                .background(Color.Black)
        )
        Box(
            Modifier
                .offset {
                    IntOffset(
                        pos.x,
                        pos.y - (crossSizePx / 2).toInt()
                    )
                } // Vertical bar centered
                .size(width = 2.dp, height = 100.dp)
                .background(Color.Black)
        )
    }
}
