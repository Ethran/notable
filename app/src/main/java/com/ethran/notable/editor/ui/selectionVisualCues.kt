package com.ethran.notable.editor.ui

import android.graphics.Rect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toComposeRect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toOffset
import androidx.compose.ui.zIndex
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set

/**
 * Light grey made of black dots. During fast refresh a real grey looks pink on a colour screen.
 * One pixel in seven is black, which darkens all colours alike.
 */
private val dottedGrey: Brush = run {
    val tile = createBitmap(7, 7)
    for (y in 0 until 7) for (x in 0 until 7) {
        if ((x + 4 * y) % 7 == 0) tile[x, y] = android.graphics.Color.BLACK
    }
    ShaderBrush(ImageShader(tile.asImageBitmap(), TileMode.Repeated, TileMode.Repeated))
}

// Whole pixels, so the lines have no grey edges.
private val rectangleOutline = Stroke(2f)
private const val CROSS_LINE_WIDTH = 4f

/** The cross where a finger holds to select, and the rectangle it drags from there, on top of all. */
@Composable
fun SelectionVisualCues(crossPosition: IntOffset?, rectangleBounds: Rect?) {
    // As large as the screen, so the dots stay in place while the rectangle grows.
    Canvas(Modifier.fillMaxSize().zIndex(1f)) {
        crossPosition?.toOffset()?.let { finger ->
            val arm = 50.dp.roundToPx().toFloat()
            drawLine(Color.Black, finger - Offset(arm, 0f), finger + Offset(arm, 0f), CROSS_LINE_WIDTH)
            drawLine(Color.Black, finger - Offset(0f, arm), finger + Offset(0f, arm), CROSS_LINE_WIDTH)
        }
        rectangleBounds?.toComposeRect()?.let { bounds ->
            drawRect(dottedGrey, bounds.topLeft, bounds.size)
            drawRect(Color.Black, bounds.topLeft, bounds.size, style = rectangleOutline)
        }
    }
}
