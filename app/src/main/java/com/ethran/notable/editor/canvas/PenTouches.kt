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
import com.ethran.notable.data.datastore.GlobalAppSettings

/**
 * Brings every touch of one editor to its [AndroidPen], also a pen that comes after a resting palm:
 * the canvas itself never gets a touch that began with a finger. With a debug setting, for devices without
 * a pen, a finger writes too; two fingers still move the page.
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
        val isDown = event.actionMasked == MotionEvent.ACTION_DOWN
        val finger = isDown && GlobalAppSettings.current.fingerWrites && event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
        val writes = pen?.onTouch(event, finger) == true
        // A second finger ends the stroke of the first, and the two make a gesture.
        tookTouch = writes || (tookTouch && !isDown && event.pointerCount == 1)
    }
}
