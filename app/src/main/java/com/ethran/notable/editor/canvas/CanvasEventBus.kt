package com.ethran.notable.editor.canvas

import android.graphics.Rect
import android.net.Uri
import com.ethran.notable.editor.PageRequest
import io.shipbook.shipbooksdk.Log
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.system.measureTimeMillis
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

object CanvasEventBus {
    /** These pages (ids) have more to show, a background or images, or changed: draw what is shown of them again, and show it. */
    val forceUpdate = MutableSharedFlow<Set<String>>()

    /**
     * Show the page again once the stroke being drawn is in it, also when it looks the same: the pen
     * goes off for that, so a change in the toolbar shows too.
     */
    val refreshUi = MutableSharedFlow<Unit>()

    /** An undo or redo changed this area of the screen: show it. */
    val historyAreaChanged = MutableSharedFlow<Rect>()

    /** Show the page now, unless it is on the screen already. */
    val refreshUiImmediately = MutableSharedFlow<Unit>(
        replay = 1, extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val reinitSignal = MutableSharedFlow<Unit>()

    /**
     * A scroll, pan or zoom starts moving the page (true) or has settled (false), in order: the
     * raw drawing controller keeps the pen off meanwhile and posts the settled page itself.
     */
    val pageMoving = MutableSharedFlow<Boolean>(extraBufferCapacity = 16)
    val reloadFromDb = MutableSharedFlow<Unit>()


    private val _isResumed = MutableStateFlow(true)

    /** The activity is resumed. Written only by [setResumed], from MainActivity's onResume/onPause. */
    val isResumed: StateFlow<Boolean> = _isResumed.asStateFlow()

    private val _hasWindowFocus = MutableStateFlow(true)

    /**
     * The activity's window has input focus; false while a focusable popup or dialog, or another
     * window, holds it. Written only by [setWindowFocus], from MainActivity.onWindowFocusChanged.
     */
    val hasWindowFocus: StateFlow<Boolean> = _hasWindowFocus.asStateFlow()

    fun setResumed(resumed: Boolean) {
        _isResumed.value = resumed
    }

    fun setWindowFocus(hasFocus: Boolean) {
        _hasWindowFocus.value = hasFocus
    }

    // It might be bad idea, but plan is to insert graphic in this, and then take it from it
    // There is probably better way
    val addImageByUri = MutableStateFlow<Uri?>(null)

    val drawingInProgress = Mutex()

    // For cleaning whole page, activated from toolbar menu
    val clearPageSignal = MutableSharedFlow<Unit>()

    /** QuickNav scrubs and their page previews. */
    val quickNav = QuickNavScrubs()

    /** Page changes asked for outside the editor's view model (QuickNav). */
    val changePage = MutableSharedFlow<PageRequest>(extraBufferCapacity = 1)


    suspend fun waitForDrawing() {
        Log.d(
            "DrawCanvas.waitForDrawing", "waiting"
        )
        val elapsed = measureTimeMillis {
            withTimeoutOrNull(3.seconds) {
                // Just to make sure wait 1ms before checking lock.
                delay(1.milliseconds)
                // Wait until drawingInProgress is unlocked before proceeding
                while (drawingInProgress.isLocked) {
                    delay(5.milliseconds)
                }
            } ?: Log.e(
                "DrawCanvas.waitForDrawing",
                "Timeout while waiting for drawing lock. Potential deadlock."
            )

        }
        when {
            elapsed > 3000 -> Log.e(
                "DrawCanvas.waitForDrawing", "Exceeded timeout ($elapsed ms)"
            )

            elapsed > 100 -> Log.w("DrawCanvas.waitForDrawing", "Took too long: $elapsed ms")
            else -> Log.d("DrawCanvas.waitForDrawing", "Finished waiting in $elapsed ms")
        }

    }

}
