package com.ethran.notable.editor.utils

import androidx.annotation.MainThread
import com.ethran.notable.data.datastore.GlobalAppSettings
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

private val log = ShipBook.getLogger("EpdRefreshArbiter")

/** With nothing moving for this long, a series of scrolls is over. */
private const val QUIET_MS = 1_000L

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
 * Fast refresh leaves ghosts of everything black that moved. The editor fades them out. Or, by a
 * setting, one full refresh clears them, with a flash, at the end of a series of scrolls. The few
 * ghosts of a selection are not worth a flash.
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
        // Before the settings are loaded, the switch for comparing is on.
        if (!DeviceCompat.isOnyxDevice || !GlobalAppSettings.loaded || !GlobalAppSettings.current.ownRefreshes) return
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

    /** The whole screen has moved since the last full refresh, so there are ghosts all over it. */
    private var screenMoved = false

    /** The full refresh that follows once nothing moves any more, until it is done. */
    private var cleaning: Job? = null

    /** Whether a full refresh is still to come. */
    val cleaningDue get() = cleaning?.isActive == true

    /** Whether the editor's pen holds the screen: a full refresh would not get through. */
    val penHolds = MutableStateFlow(false)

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
     * [wholeScreen]: what moves is not only a part of the screen, such as a selection.
     */
    fun acquire(owner: String, wholeScreen: Boolean = true): Handle {
        checkMainThread("EpdRefreshArbiter.acquire")
        if (wholeScreen) screenMoved = true
        liveHandles++
        log.d("acquire($owner): $liveHandles live")
        if (liveHandles == 1) setFast(true)
        return Handle(owner)
    }

    /**
     * Holds fast refresh for one step of something that moves: a moment longer than until the next
     * step, so it ends by itself however the movement ends.
     */
    fun holdForStep(owner: String, wholeScreen: Boolean = true) =
        acquire(owner, wholeScreen).releaseAfterMillis(GESTURE_REFRESH_SETTLE_MS)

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
        cleaning?.cancel()
        if (fast) {
            EpdController.applyTransientUpdate(UpdateMode.ANIMATION_X)
            log.d("Animation mode enabled")
        } else {
            // The demo passes true: a full refresh at once, so after every single scroll.
            EpdController.clearTransientUpdate(false)
            if (screenMoved && GlobalAppSettings.current.flashAfterScroll) cleaning = scope.launch {
                delay(QUIET_MS.milliseconds)
                penHolds.first { !it }
                screenMoved = false
                refreshScreen(UpdateMode.GC)
                log.d("Full refresh")
            }
            log.d("Animation mode disabled")
        }
        _isFast.value = fast
    }
}
