package com.ethran.notable.editor.state

import com.ethran.notable.data.Ink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The ink copied last, or null if nothing has been copied since the app started. Its place is counted from the
 * corner of the view it was copied in, so that a paste lands at the same place on the screen.
 */
object ClipboardStore {
    private val _content = MutableStateFlow<Ink?>(null)
    val content: StateFlow<Ink?> = _content.asStateFlow()

    fun set(ink: Ink) {
        _content.value = ink
    }

    fun get(): Ink? = _content.value
}
