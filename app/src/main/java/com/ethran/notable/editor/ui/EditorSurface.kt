package com.ethran.notable.editor.ui

import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.SelectionController
import com.ethran.notable.editor.canvas.DrawCanvas
import com.ethran.notable.editor.canvas.FastInkView
import com.ethran.notable.editor.canvas.PenTouches
import com.ethran.notable.editor.state.History
import io.shipbook.shipbooksdk.ShipBook

private val log = ShipBook.getLogger("EditorSurface")

/** The page's drawing surface; a tap or stroke of the pen on it puts an open [selection] down. */
@Composable
fun EditorSurface(
    viewModel: EditorViewModel,
    page: PageView,
    history: History,
    selection: SelectionController,
    penTouches: PenTouches,
) {
    val coroutineScope = rememberCoroutineScope()
    log.i("recompose surface")

    AndroidView(
        factory = { ctx ->
            val canvas = DrawCanvas(
                context = ctx,
                coroutineScope = coroutineScope,
                viewModel = viewModel,
                page = page,
                history = history,
                selection = selection,
            )
            canvas.registerObservers()
            val pen = canvas.androidPen
            penTouches.pen = pen
            if (pen == null) canvas
            else FrameLayout(ctx).apply {
                addView(canvas)
                addView(FastInkView(ctx).also { pen.fastInk = it })
                addView(pen.exactInk)
            }
        },
        modifier = Modifier.fillMaxSize()
    )
}
