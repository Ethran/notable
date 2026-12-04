package com.ethran.notable.editor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.ethran.notable.R
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.data.datastore.BUTTON_SIZE
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.ui.noRippleClickable
import kotlin.math.max

// As the firmware draws the lasso.
private val lassoStroke = Stroke(width = 3f)
private val lassoColor = Color.Gray

/**
 * The lasso [stroke] (screen pixels) and the "Select below" button under its end. Tapping the
 * button selects; tapping anywhere else dismisses both.
 */
@Composable
fun SelectBelowButton(
    stroke: List<SimplePointF>, isToolbarOpen: Boolean, onAnswer: (select: Boolean) -> Unit
) {
    val path = remember(stroke) {
        Path().apply {
            stroke.firstOrNull()?.let { moveTo(it.x, it.y) }
            stroke.drop(1).forEach { lineTo(it.x, it.y) }
        }
    }
    val end = stroke.lastOrNull() ?: return
    Box(Modifier.fillMaxSize().noRippleClickable { onAnswer(false) }) {
        Canvas(Modifier.fillMaxSize()) { drawPath(path, lassoColor, style = lassoStroke) }
        Layout(
            content = {
                Text(
                    text = stringResource(R.string.select_below),
                    color = Color.Black,
                    modifier = Modifier
                        .background(Color.White)
                        .border(2.dp, Color.Black)
                        .noRippleClickable { onAnswer(true) }
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                )
            },
            modifier = Modifier.fillMaxSize(),
        ) { measurables, constraints ->
            val button = measurables.single().measure(Constraints())
            val toolbarAtTop = GlobalAppSettings.current.toolbarPosition == AppSettings.Position.Top
            val bar = if (isToolbarOpen) (BUTTON_SIZE + 2).dp.roundToPx() else 0
            val top = if (toolbarAtTop) bar else 0
            val bottom = constraints.maxHeight - if (toolbarAtTop) 0 else bar
            val gap = 4.dp.roundToPx()
            val x = end.x.toInt() - button.width / 2
            val below = end.y.toInt() + gap
            val y = if (below + button.height <= bottom) below
            else end.y.toInt() - gap - button.height
            layout(constraints.maxWidth, constraints.maxHeight) {
                button.place(
                    x.coerceIn(0, max(0, constraints.maxWidth - button.width)),
                    y.coerceIn(top, max(top, bottom - button.height)),
                )
            }
        }
    }
}
