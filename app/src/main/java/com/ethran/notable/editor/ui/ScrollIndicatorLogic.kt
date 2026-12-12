package com.ethran.notable.editor.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import com.ethran.notable.editor.utils.EpdRefreshArbiter
import com.ethran.notable.gestures.GESTURE_REFRESH_SETTLE_MS
import com.ethran.notable.gestures.GestureActions

internal fun along(vertical: Boolean, d: Float) = if (vertical) Offset(0f, d) else Offset(d, 0f)

internal fun axis(vertical: Boolean, o: Offset) = if (vertical) o.y else o.x

/** The page scroll of one gesture on a scroll indicator, made through [actions]. */
internal class IndicatorScroll(private val vertical: Boolean, private val actions: GestureActions) {
    private var token: Int? = null
    private var refresh: EpdRefreshArbiter.Handle? = null

    /** Pans the page [d] screen pixels along the axis, in one transform for the whole gesture. */
    fun pan(d: Float) {
        val t = token ?: actions.beginTransform().also {
            token = it
            refresh = EpdRefreshArbiter.acquire("scroll-indicator")
        }
        actions.requestTransform(t, along(vertical, d), 1f, Offset.Zero)
    }

    /** Scrolls the page [d] screen pixels along the axis at once. */
    fun jump(d: Float) {
        refresh = EpdRefreshArbiter.acquire("scroll-indicator-tap")
        actions.requestScroll(along(vertical, d))
    }

    fun end() {
        token?.let(actions::settleTransform)
        refresh?.releaseAfterMillis(GESTURE_REFRESH_SETTLE_MS)
    }
}

/**
 * Runs [gesture] with the indicators held: [onHoldChange] gets true before it and false after,
 * and the scroll it made is settled.
 */
internal suspend fun AwaitPointerEventScope.holdIndicator(
    vertical: Boolean,
    actions: GestureActions,
    onHoldChange: (Boolean) -> Unit,
    gesture: suspend AwaitPointerEventScope.(IndicatorScroll) -> Unit,
) {
    onHoldChange(true)
    val scroll = IndicatorScroll(vertical, actions)
    try {
        gesture(scroll)
    } finally {
        scroll.end()
        onHoldChange(false)
    }
}
