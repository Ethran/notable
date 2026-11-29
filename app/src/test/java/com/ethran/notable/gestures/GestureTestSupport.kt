package com.ethran.notable.gestures

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType

// Readable wrappers around the raw-value update overload for synthetic
// gesture sequences. Timestamps use the same arbitrary base as the test
// clock (see T0 in the test classes).

internal fun PointerTracker.down(id: Long, x: Float, y: Float, at: Long) =
    update(id, Offset(x, y), pressed = true, timestamp = at)

internal fun PointerTracker.moveTo(id: Long, x: Float, y: Float, at: Long) =
    update(id, Offset(x, y), pressed = true, timestamp = at)

internal fun PointerTracker.up(id: Long, x: Float, y: Float, at: Long) =
    update(id, Offset(x, y), pressed = false, timestamp = at)

/** One touch change, for a pointer event of several ([PointerTracker.update] with a list). */
internal fun touch(id: Long, x: Float, y: Float, pressed: Boolean, at: Long) = PointerInputChange(
    id = PointerId(id),
    uptimeMillis = at,
    position = Offset(x, y),
    pressed = pressed,
    previousUptimeMillis = at,
    previousPosition = Offset(x, y),
    previousPressed = true,
    isInitiallyConsumed = false,
    type = PointerType.Touch,
)
