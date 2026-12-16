package com.ethran.notable.gestures

import androidx.compose.ui.unit.IntRect

/**
 * A recognized gesture — the value between recognition and acting on it.
 * Produced by [classifyGesture] at gesture end (plus [DoubleTap] and
 * [HoldSelect], which the receiver emits itself: double-tap needs awaiting a
 * second down, hold-select is the end of a modal mode). Continuous modes
 * (the one-finger scroll and the two-finger transform: pan plus pinch zoom)
 * stay streamed callbacks; they are not events.
 */
sealed interface GestureEvent {
    enum class Direction { Left, Right }

    data class Tap(val fingers: Int) : GestureEvent
    data object DoubleTap : GestureEvent
    data class Swipe(val fingers: Int, val direction: Direction) : GestureEvent
    data class HoldSelect(val rect: IntRect) : GestureEvent
}
