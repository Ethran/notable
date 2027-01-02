package com.ethran.notable.testing

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.createBitmap
import androidx.test.platform.app.InstrumentationRegistry
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.ScreenTransform

/** A pinch of [showing] by [factor] about [pivot], previewed then settled without the snap. */
suspend fun PageView.pinchAndSettle(showing: Long, factor: Float, pivot: Offset = Offset.Zero) {
    previewTransform(showing, listOf(ScreenTransform(scaleFactor = factor, zoomPivotPx = pivot)))
    settleTransform(showing, samples = emptyList(), snapPivotPx = null)
}

/**
 * Moves the view of [showing] by [delta] screen pixels, in both axes (its scroll grows by [delta] / zoom),
 * on the gestures' path: a pan of the content by -[delta].
 */
suspend fun PageView.moveViewBy(showing: Long, delta: Offset) =
    previewTransform(showing, listOf(ScreenTransform(pan = -delta)))

/** What the view shows on the screen now, during a zoom too. Not to be called on the main thread. */
fun PageView.shownPicture(): Bitmap = createBitmap(viewWidth, viewHeight).also { picture ->
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
        drawScreen(Canvas(picture), Rect(0, 0, viewWidth, viewHeight))
    }
}
