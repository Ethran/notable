package com.ethran.notable.editor.utils

import android.os.SystemClock
import androidx.annotation.MainThread
import com.ethran.notable.gestures.GESTURE_REFRESH_SETTLE_MS
import com.ethran.notable.utils.checkMainThread
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.api.device.epd.UpdateMode
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

private val log = ShipBook.getLogger("EpdRefreshArbiter")

/**
 * Sole owner of fast refresh, the firmware's animation mode: quick but rough, black and white.
 *
 * It is one state for the whole tablet, wanted by several independent
 * interactions (gesture scrolling, an active selection, page reorder, UI
 * scrolls). Instead of each of them toggling it directly — where the
 * last writer wins and a delayed "off" from one module can land in the
 * middle of another's gesture — every interested party [acquire]s a
 * [Handle] for the duration of its interaction and releases it when done.
 * Fast refresh stays on as long as at least one handle is live.
 *
 * A handle counts as live until its release *settles*: the delayed release
 * keeps the mode held for the settle period, so a new acquire during
 * that window simply overlaps and no off/on flicker occurs.
 *
 * Fast refresh leaves ghosts of everything black that moved. The editor lets those of a page that
 * has moved fade out.
 */
@MainThread
object EpdRefreshArbiter {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /**
     * Shows each picture as soon as the app posts it. By itself, the firmware first waits for 80 ms
     * without another one. It also redraws the whole screen after every tap, so all ink blinks, and
     * flashes after every 20th. It starts that anew for the app that comes to the front, so this is
     * to be called each time. Nothing is saved.
     */
    fun takeOver() {
        if (!DeviceCompat.isOnyxDevice) return
        // Not in the SDK.
        runCatching {
            val int = Int::class.java
            Class.forName("android.onyx.ViewUpdateHelper")
                .getMethod("debouncer", Boolean::class.java, int, int, int, int)
                .invoke(null, false, 0, 0, 0, 0)
        }.onFailure { log.w("The firmware still decides when the screen refreshes: $it") }
    }

    private var liveHandles = 0

    private val _isFast = MutableStateFlow(false)

    /** Fast refresh is on. The editor's pen waits for its end ([RawDrawingController][com.ethran.notable.editor.canvas.RawDrawingController]). */
    val isFast: StateFlow<Boolean> = _isFast.asStateFlow()

    class Handle internal constructor(private val owner: String) {
        private var released = false

        /** Releases immediately. Safe to call more than once. */
        fun release() {
            if (released) return
            released = true
            decrement(owner)
        }

        /** Keeps fast refresh held for [millis], then releases. */
        fun releaseAfterMillis(millis: Long) {
            if (released) return
            released = true
            scope.launch {
                delay(millis.milliseconds)
                decrement(owner)
            }
        }
    }

    /**
     * Turns fast refresh on (if it is not already) and returns the
     * handle that keeps it on. Every acquire must be paired with exactly
     * one release on all exit paths, or the screen stays rough and the pen off.
     */
    fun acquire(owner: String): Handle {
        checkMainThread("EpdRefreshArbiter.acquire")
        liveHandles++
        log.d("acquire($owner): $liveHandles live")
        if (liveHandles == 1) setFast(true)
        return Handle(owner)
    }

    /** When the last step of [holdForStep] ends, and what waits for that. */
    private var stepsEnd = 0L
    private var steps: Job? = null

    /**
     * Holds fast refresh for one step of something that moves: a moment longer than until the next
     * step, so it ends by itself however the movement ends.
     */
    fun holdForStep(owner: String) {
        stepsEnd = SystemClock.uptimeMillis() + GESTURE_REFRESH_SETTLE_MS
        if (steps?.isActive == true) return
        val handle = acquire(owner)
        steps = scope.launch {
            while (SystemClock.uptimeMillis() < stepsEnd) delay((stepsEnd - SystemClock.uptimeMillis()).milliseconds)
            handle.release()
        }
    }

    private fun decrement(owner: String) {
        checkMainThread("EpdRefreshArbiter.release")
        liveHandles--
        log.d("release($owner): $liveHandles live")
        if (liveHandles == 0) setFast(false)
    }

    // reference:
    // https://github.com/onyx-intl/OnyxAndroidDemo/blob/d3a1ffd3af231fe4de60a2a0da692c17cb35ce31/app/OnyxPenDemo/src/main/java/com/onyx/android/eink/pen/demo/ui/PenDemoActivity.java#L500
    private fun setFast(fast: Boolean) {
        if (!DeviceCompat.isOnyxDevice) return
        if (fast) {
            EpdController.applyTransientUpdate(UpdateMode.ANIMATION_X)
            log.d("Animation mode enabled")
        } else {
            // The demo passes true: a full refresh at once, so after every single scroll.
            EpdController.clearTransientUpdate(false)
            log.d("Animation mode disabled")
        }
        _isFast.value = fast
    }
}
