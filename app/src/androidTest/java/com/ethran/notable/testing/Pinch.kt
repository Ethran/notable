package com.ethran.notable.testing

import androidx.compose.ui.geometry.Offset
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.ScreenTransform

/** A pinch of [pageId] by [factor] about [pivot], settled as the editor ends one, but not snapped. */
suspend fun PageView.pinchAndSettle(pageId: String, factor: Float, pivot: Offset = Offset.Zero) =
    settleTransform(pageId, listOf(ScreenTransform(scaleFactor = factor, zoomPivotPx = pivot)), zoomPivotPx = null)
