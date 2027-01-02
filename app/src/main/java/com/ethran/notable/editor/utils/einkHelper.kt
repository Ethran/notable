package com.ethran.notable.editor.utils

import android.annotation.SuppressLint
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.Window
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.IntRect
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.gestures.GESTURE_REFRESH_SETTLE_MS
import com.ethran.notable.utils.logCallStack
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.api.device.epd.UpdateMode
import com.onyx.android.sdk.api.device.epd.UpdateOption
import com.onyx.android.sdk.device.Device
import com.onyx.android.sdk.utils.DeviceInfoUtil
import io.shipbook.shipbooksdk.ShipBook
import kotlin.math.max
import kotlin.math.min

private val log = ShipBook.getLogger("einkHelper")

fun setRecommendedMode() {
    EpdController.setAppScopeRefreshMode(UpdateOption.NORMAL)
    log.d("Changed to NORMAL mode")
}

fun isRecommendedRefreshMode(): Boolean {
    val updateOption: UpdateOption = Device.currentDevice().appScopeRefreshMode
    return updateOption == UpdateOption.NORMAL || updateOption == UpdateOption.REGAL
}

fun getCurRefreshModeString(): String {
    return (Device.currentDevice().appScopeRefreshMode).toString()
}

/**
 * Attempts to set the refresh mode for a view using the Onyx EPDController.
 * Catches and logs exceptions to prevent crashes on unsupported devices or update modes.
 * Returns true if successful, false otherwise.
 * This is necessary because the Onyx library is unstable and unreliable.
 */
@IgnorableReturnValue
private fun tryToSetRefreshMode(view: View, mode: UpdateMode): Boolean {
    return try {
        EpdController.setViewDefaultUpdateMode(view, mode)
        log.d("Set update mode $mode")
        true
    } catch (e: NullPointerException) {
        log.d("Device does not support update mode $mode (NullPointerException): ${e.message}")
        false
    } catch (e: IllegalArgumentException) {
        log.d("Device does not support update mode $mode (IllegalArgumentException): ${e.message}")
        false
    } catch (e: Exception) {
        log.e("Unexpected error when setting update mode $mode: ${e.message}", e)
        false
    }
}

fun onSurfaceInit(view: View) {
    log.v("onSurfaceInit, (${view.left}, ${view.top} - ${view.right}, ${view.bottom})")
    if (!tryToSetRefreshMode(view, UpdateMode.HAND_WRITING_REPAINT_MODE))
        tryToSetRefreshMode(view, UpdateMode.REGAL)
    EpdController.enablePost(1)
}

fun onSurfaceChanged(view: View) {
    EpdController.enablePost(view, 1)

}


/** Where raw drawing works ([limit]) and where it must not ([exclude], the toolbar). */
data class RawDrawingArea(val limit: Rect, val exclude: Rect)

/**
 * Where raw drawing works on [view]: the [penArea] (the sheet's area, or the whole view), but not
 * the toolbar.
 */
fun rawDrawingArea(view: View, toolbarHeight: Int, penArea: IntRect): RawDrawingArea {
    val viewWidth = view.width
    val viewHeight = view.height
    return if (GlobalAppSettings.current.toolbarPosition == AppSettings.Position.Top) {
        RawDrawingArea(
            limit = Rect(penArea.left, max(penArea.top, toolbarHeight), penArea.right, penArea.bottom),
            exclude = Rect(0, 0, viewWidth, toolbarHeight),
        )
    } else {
        RawDrawingArea(
            limit = Rect(penArea.left, penArea.top, penArea.right, min(penArea.bottom, viewHeight - toolbarHeight)),
            exclude = Rect(0, viewHeight - toolbarHeight, viewWidth, viewHeight),
        )
    }
}

fun refreshScreenRegion(view: View, dirtyRect: Rect) {
    if (!view.isAttachedToWindow) {
        log.e("View is not attached to window")
        logCallStack("refreshScreenRegion")
    }
    EpdController.refreshScreenRegion(
        view,
        dirtyRect.left,
        dirtyRect.top,
        dirtyRect.width(),
        dirtyRect.height(),
        UpdateMode.ANIMATION_MONO
    )
}

fun refreshScreen() {
    EpdController.repaintEveryThing(UpdateMode.REGAL_PLUS)
}



/**
 * Fast refresh while anything inside scrolls. One around a window's whole content is enough: every
 * Compose scrollable (Lazy*, scrollable()) reports its moves up to here. What scrolls without nested
 * scroll, such as the page in the editor, holds fast refresh itself.
 */
fun Modifier.autoEInkAnimationOnScroll(): Modifier =
    if (DeviceCompat.isOnyxDevice) nestedScroll(ScrollRefresh) else this

/**
 * Holds fast refresh during a scroll. Each hold runs out by itself, because a list that goes away
 * in the middle of a fling reports no end.
 */
private object ScrollRefresh : NestedScrollConnection {
    // A fling has dozens of moves a second, so the hold is renewed only this often. It lasts that
    // much longer than the settle time, so the last move always gets the whole settle time.
    private const val RENEW_EVERY_MS = 250L
    private var nextRenewalUptimeMs = 0L

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        val now = SystemClock.uptimeMillis()
        if (consumed != Offset.Zero && now >= nextRenewalUptimeMs) {
            nextRenewalUptimeMs = now + RENEW_EVERY_MS
            EpdRefreshArbiter.acquire("scroll-ui").releaseAfterMillis(RENEW_EVERY_MS + GESTURE_REFRESH_SETTLE_MS)
        }
        return Offset.Zero
    }
}

/**
 * Keeps out the system's own fast refresh, which ends ours 1 s after a swipe, with a flash: a window that opts out of
 * long screenshots doesn't get it. Call before [window]'s first layout. Android 12 and later.
 */
fun disableFirmwareScrollRefresh(window: Window) {
    if (!DeviceCompat.isOnyxDevice || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    window.decorView.scrollCaptureHint = View.SCROLL_CAPTURE_HINT_EXCLUDE_DESCENDANTS
}

/**
 * Stops the refreshes the firmware makes by itself: the first picture after a lift of the pen or a finger lets all
 * ink on the screen fade and come back, every 20th tap flashes, and each picture is held back for 80 ms. They start
 * again for the app that comes to the front, so call this each time. Nothing is saved.
 */
@SuppressLint("PrivateApi") // the SDK has no call for this; where it is missing, all stays as it was
fun disableFirmwareTapRefresh() {
    if (!DeviceCompat.isOnyxDevice) return
    runCatching {
        val int = Int::class.java
        Class.forName("android.onyx.ViewUpdateHelper")
            .getMethod("debouncer", Boolean::class.java, int, int, int, int)
            .invoke(null, false, 0, 0, 0, 0)
    }.onFailure { log.w("The firmware still decides when the screen refreshes: $it") }
}

object DeviceCompat {
    /**
     * True when running on an ONYX BOOX device and Onyx SDK classes are present.
     * Checks manufacturer/brand and that a core Onyx class exists at runtime.
     */
    val isOnyxDevice: Boolean by lazy {
        isOnyxManufacturer() && isOnyxSdkAvailable()
    }

    private fun isOnyxManufacturer(): Boolean {
        return "ONYX".equals(Build.MANUFACTURER, ignoreCase = true)
                || "ONYX".equals(Build.BRAND, ignoreCase = true)
    }

    private fun isOnyxSdkAvailable(): Boolean {
        return try {
            Class.forName("com.onyx.android.sdk.pen.TouchHelper")
            true
        } catch (e: ClassNotFoundException) {
            false
        }
    }

    fun isColorDevice(): Boolean {
        if (!isOnyxDevice) return true
        return try {
            DeviceInfoUtil.isColorDevice()
        } catch (e: Exception) {
            log.e("Failed to check if device is color: ${e.message}")
            false
        }
    }

    /**
     * How long a post needs to reach the panel before the pen comes back on: 500ms color, 300ms
     * monochrome. With less, the post is lost along with the firmware's ink (measured on a BOOX).
     */
    fun postSettleMillis(): Long = if (isColorDevice()) 500 else 300

    /**
     * How long the pen stays off after an erase commit: 150ms for a stroke erase, 500ms for an
     * area (lasso) erase and for scribble-to-erase (150ms was too short after a large scribble).
     */
    fun eraseSettleMillis(areaErase: Boolean): Long = if (areaErase) 500 else 150
}