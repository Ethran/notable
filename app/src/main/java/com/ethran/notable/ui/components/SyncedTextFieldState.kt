package com.ethran.notable.ui.components

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow

/**
 * A [TextFieldState] for a text field whose value is held elsewhere, such as a view model.
 * What the user types goes to [onValueChange]; a new [value] from outside replaces the text.
 * A [value] that is only the echo of the field's own last report is skipped: by the time it
 * arrives the user may have typed more, and applying it would drop those keystrokes.
 */
@Composable
fun rememberSyncedTextFieldState(value: String, onValueChange: (String) -> Unit): TextFieldState {
    val state = rememberTextFieldState(value)
    val lastReported = remember { arrayOf(value) }
    val currentValue by rememberUpdatedState(value)
    val currentOnValueChange by rememberUpdatedState(onValueChange)
    LaunchedEffect(value) {
        if (value != lastReported[0] && state.text.toString() != value) {
            lastReported[0] = value
            state.setTextAndPlaceCursorAtEnd(value)
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }.collect {
            if (it != currentValue) {
                lastReported[0] = it
                currentOnValueChange(it)
            }
        }
    }
    return state
}
