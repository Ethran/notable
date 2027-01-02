package com.ethran.notable.editor.canvas

import android.view.MotionEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.motionEventSpy
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Brings every touch of one editor to its [AndroidPen], also a pen that comes after a resting palm:
 * the canvas itself never gets a touch that began with a finger.
 */
class PenTouches {
    /** The pen of the editor's canvas; null with an Onyx pen, whose strokes come from the SDK. */
    var pen by mutableStateOf<AndroidPen?>(null)

    /** The touch under way is, or was, a stroke: no gesture is made of it. */
    var tookTouch = false
        private set

    /** For what gets all touches of the editor. Goes before the gestures, which ask [tookTouch]. */
    @OptIn(ExperimentalComposeUiApi::class)
    fun modifier(): Modifier = if (pen == null) Modifier else Modifier
        .motionEventSpy(::onTouch)
        .pointerInput(this) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    // A stroke still open now was cancelled: [onTouch] isn't told when Compose cancels a touch.
                    if (event.changes.none { it.pressed }) pen?.cancel()
                }
            }
        }

    private fun onTouch(event: MotionEvent) {
        val writes = pen?.onTouch(event) == true
        tookTouch = writes || tookTouch && event.actionMasked != MotionEvent.ACTION_DOWN
    }
}
