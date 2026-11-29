package com.ethran.notable.gestures

import android.graphics.Rect
import androidx.compose.ui.geometry.Offset

/**
 * The complete surface the gesture pipeline needs from the editor. The
 * gestures package depends only on this interface; [com.ethran.notable.editor.EditorControlTower]
 * implements it. Keeping the boundary here means gesture code can be tested
 * against a fake and never reaches into editor internals directly.
 */
interface GestureActions {
    /** Moves the content by [delta] screen pixels, as a finger dragging it (one-finger scroll). */
    fun requestScroll(delta: Offset)

    /**
     * Starts a two-finger pan and zoom. Returns its token, for [requestTransform] and
     * [settleTransform]. The pen stays off until it has settled.
     */
    fun beginTransform(): Int

    /**
     * One input sample of transform [token]: the content moves by [pan] screen pixels, then zooms
     * by [scaleFactor] about [zoomPivotPx] (screen coordinates), the page point there staying there.
     * Shown as a preview of the screen the transform started from, until it settles.
     */
    fun requestTransform(token: Int, pan: Offset, scaleFactor: Float, zoomPivotPx: Offset)

    fun goToNextPage()
    fun goToPreviousPage()
    fun toggleTool()
    fun toggleZen()
    fun undo()
    fun redo()

    /** A finger gesture (selection, scroll, pan or zoom) is on the canvas; the pen stays off meanwhile. */
    fun setTouchGestureActive(active: Boolean)
    fun showHint(text: String)

    /** Select the page content inside [rect] (screen coordinates). */
    fun selectRectangle(rect: Rect)

    /**
     * Ends transform [token], after the samples requested before: if it zoomed (about
     * [lastZoomPivotPx], null if it did not), a zoom close to the fit's or to 100% snaps to it; the
     * page is drawn afresh at its final viewport, and the pen may draw again.
     */
    fun settleTransform(token: Int, lastZoomPivotPx: Offset?)
}
