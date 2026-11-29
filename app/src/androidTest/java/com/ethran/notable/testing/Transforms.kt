package com.ethran.notable.testing

import androidx.compose.ui.geometry.Offset
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.ScreenTransform

/** A pinch of [pageId] by [factor] about [pivot], previewed then settled without the snap. */
suspend fun PageView.pinchAndSettle(pageId: String, factor: Float, pivot: Offset = Offset.Zero) {
    previewTransform(pageId, listOf(ScreenTransform(scaleFactor = factor, zoomPivotPx = pivot)))
    settleTransform(pageId, samples = emptyList(), snapPivotPx = null)
}

/**
 * A scroll of [pageId] that moves the view by [delta] screen pixels (its scroll grows by
 * [delta] / zoom), on the gestures' path: a pan of the content by -[delta].
 */
suspend fun PageView.scrollBy(pageId: String, delta: Offset) =
    previewTransform(pageId, listOf(ScreenTransform(pan = -delta)))
