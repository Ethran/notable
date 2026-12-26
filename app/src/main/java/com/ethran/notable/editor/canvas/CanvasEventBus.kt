package com.ethran.notable.editor.canvas

import android.net.Uri
import com.ethran.notable.editor.PageRequest
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object CanvasEventBus {
    /** The background of the page shown changed, or a sharper one is ready: draw the page again. */
    val forceUpdate = MutableSharedFlow<Unit>()
    val reinitSignal = MutableSharedFlow<Unit>()

    /** A scroll, pan or zoom moves the page: the pen is off. Written only by EditorControlTower. */
    val pageMoving = MutableStateFlow(false)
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

    // For cleaning whole page, activated from toolbar menu
    val clearPageSignal = MutableSharedFlow<Unit>()

    /** QuickNav scrubs and their page previews. */
    val quickNav = QuickNavScrubs()

    /** Page changes asked for outside the editor's view model (QuickNav). */
    val changePage = MutableSharedFlow<PageRequest>(extraBufferCapacity = 1)

}
