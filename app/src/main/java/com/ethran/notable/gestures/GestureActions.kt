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
    /** The page takes input: its load has ended. A hold selects only then. */
    val isPageReady: Boolean

    /** A page cut is open: a one-finger drag inserts space there ([insertSpace]) and doesn't scroll. */
    val isPageCutOpen: Boolean

    /** Moves the ink below the open page cut down by [drag] screen pixels, as one edit. */
    fun insertSpace(drag: Float)

    /**
     * Moves the content by [delta] screen pixels at once, as a finger dragging it (a tap on a
     * scroll strip): a transform of one step.
     */
    fun requestScroll(delta: Offset)

    /**
     * Starts a two-finger pan and zoom, or a one-finger scroll. Returns its token, for
     * [requestTransform] and [settleTransform]. The pen stays off until it has settled: its last
     * step drawn, the page posted and that post settled on the panel.
     */
    fun beginTransform(): Int

    /**
     * One input sample of transform [token]: the content moves by [pan] screen pixels, then zooms
     * by [scaleFactor] about [zoomPivotPx] (screen coordinates), the page point there staying there.
     * Shown as a scroll until the transform zooms, then as a preview, until it settles.
     */
    fun requestTransform(token: Int, pan: Offset, scaleFactor: Float, zoomPivotPx: Offset)

    fun goToNextPage()
    fun goToPreviousPage()
    fun toggleTool()
    fun toggleZen()
    fun undo()
    fun redo()

    /** A selection rectangle is being held/dragged; the pen stays off meanwhile. */
    fun setSelectionGestureActive(active: Boolean)
    fun showHint(text: String)

    /** Select the page content inside [rect] (screen coordinates). */
    fun selectRectangle(rect: Rect)

    /**
     * Ends transform [token], after the samples requested before: if it zoomed, a zoom close to the
     * fit's or to 100% snaps to it; the page is drawn afresh at its final viewport, and the pen may
     * draw again once that has reached the panel.
     */
    fun settleTransform(token: Int)
}
