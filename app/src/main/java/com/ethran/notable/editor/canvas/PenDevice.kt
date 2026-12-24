package com.ethran.notable.editor.canvas

import android.view.View
import com.ethran.notable.editor.utils.ERASER_SWATH_WIDTH
import com.ethran.notable.editor.utils.Eraser
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.device.Device
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.style.StrokeStyle
import io.shipbook.shipbooksdk.ShipBook

private val log = ShipBook.getLogger("RawDrawing")

/**
 * The width of the side-button eraser's track ([StrokeStyle.SOFT_ERASER]): the diameter
 * `handleErase` deletes, so the track shows what goes. It comes from [Device.setStrokeParameters],
 * not from the pen's stroke width. With [StrokeStyle.MARKER] instead, the eraser channel takes the
 * pen's width, so the first erase after a thin pen draws a thin track.
 */
private const val ERASER_STROKE_WIDTH = ERASER_SWATH_WIDTH

/**
 * That style's 2nd and 3rd parameters: shape (edge, smoothing), not colour. Sweeping the first from
 * 0.01 to 0.8 on a device changed the track only slightly and never its colour.
 */
private const val ERASER_STROKE_PARAM1 = 0.5f
private const val ERASER_STROKE_PARAM2 = 1f // effect unknown; the value found to work

/**
 * The eraser track's colour. The eraser channel has no colour of its own: the firmware uses the
 * global stroke colour, so this is set when an erase begins.
 */
private val ERASER_INDICATOR_COLOR = android.graphics.Color.BLACK

/**
 * [StrokeStyle.DASH] as the lasso eraser's track: a dotted outline. Parameters found by experiment
 * on a BOOX, none verified: [0] = 5 is probably the line thickness; [1] = 9, [2] = 9, [3] = 0 are
 * probably dash length, gap length and phase. Device-wide, not per helper.
 */
private val DASH_PARAMS = floatArrayOf(5f, 9f, 9f, 0f)

/** The nib angle calligraphy strokes are saved and drawn with. */
private const val CALLIGRAPHY_NIB_DEGREES = 45f

/**
 * The raw-drawing calls of one Onyx `TouchHelper`, as the SDK (onyxsdk-pen 1.5.9) implements them:
 * - [setRenderEnabled] and [setInputEnabled] do nothing unless a session is open and their own
 *   flag differs from the value;
 * - [setDrawingEnabled] is render, then input, then [resetPenDefaults], which runs every time;
 * - [openSession] clears both flags; after [closeSession] every setter is a no-op;
 * - [closeSession] also drops the pen manager's host view (`EpdPenManager.quitDrawing`), and
 *   `openRawDrawing` does not restore it, so [openSession] binds the host view again first.
 * What [configure] sets applies whether input and render are on or not, the area with the pen off
 * at once.
 *
 * Only [RawDrawingController] calls these, and only [TouchHelperPenDevice] calls the SDK.
 */
interface PenDevice {
    /** `setRawDrawingEnabled`. */
    fun setDrawingEnabled(enabled: Boolean)

    /** `isRawDrawingRenderEnabled =`. */
    fun setRenderEnabled(enabled: Boolean)

    /** `setRawInputReaderEnable`. */
    fun setInputEnabled(enabled: Boolean)

    /** `resetPenDefaultRawDrawing`: brush channel on, eraser channel off (device-wide). */
    fun resetPenDefaults()

    /**
     * How the pen draws and where. Set again after every [resetPenDefaults], which turns the eraser's
     * track off, and before input comes on: the SDK's callbacks come after the firmware has started
     * a stroke, so this cannot wait for one.
     */
    fun configure(setup: PenSetup)

    /**
     * Binds the host view, then opens a session over [area]; render and input start off. Works the
     * same for the first session and after [closeSession].
     */
    fun openSession(area: PenArea)

    /** `closeRawDrawing`: every setter is a no-op until the next [openSession]. */
    fun closeSession()
}

/** A [PenDevice] for surfaces without an Onyx pen: there is no firmware layer to drive. */
object NoPenDevice : PenDevice {
    override fun setDrawingEnabled(enabled: Boolean) = Unit
    override fun setRenderEnabled(enabled: Boolean) = Unit
    override fun setInputEnabled(enabled: Boolean) = Unit
    override fun resetPenDefaults() = Unit
    override fun configure(setup: PenSetup) = Unit
    override fun openSession(area: PenArea) = Unit
    override fun closeSession() = Unit
}

/**
 * [PenDevice] over a real [TouchHelper]: the only place that calls the SDK's raw-drawing switches
 * and sets the firmware's live pen style. Logs every switch, so the log shows exactly what the
 * firmware was told and in which order.
 *
 * @param hostView and [callback]: what the helper was created with, bound again on every
 *   [openSession] (as Onyx's pen demo does before each `openRawDrawing`).
 */
class TouchHelperPenDevice(
    private val helper: TouchHelper,
    private val hostView: View,
    private val callback: RawInputCallback,
) : PenDevice {
    /** The area the open session has. */
    private var areaSet: PenArea? = null

    override fun setDrawingEnabled(enabled: Boolean) =
        timed("setRawDrawingEnabled($enabled)") { helper.setRawDrawingEnabled(enabled) }

    override fun setRenderEnabled(enabled: Boolean) =
        timed("setRawDrawingRenderEnabled($enabled)", verbose = true) {
            helper.isRawDrawingRenderEnabled = enabled
        }

    override fun setInputEnabled(enabled: Boolean) =
        timed("setRawInputReaderEnable($enabled)") { helper.setRawInputReaderEnable(enabled) }

    override fun resetPenDefaults() =
        timed("resetPenDefaultRawDrawing") { helper.resetPenDefaultRawDrawing() }

    override fun configure(setup: PenSetup) {
        if (setup.area != areaSet) timed("set area ${setup.area}") { setArea(setup.area) }
        enableEraserTrack(setup.eraser)
        timed("set ${setup.stroke}") { setStroke(setup.stroke) }
    }

    override fun openSession(area: PenArea) {
        timed("openRawDrawing($area)") {
            helper.debugLog(false)
            // Ink of an earlier session may still keep everything but ink off the panel.
            EpdController.enablePost(1)
            // closeRawDrawing cleared the pen manager's host view; the limit rect set here
            // replaces the visible rect bindHostView sets.
            helper.bindHostView(hostView, callback)
            setArea(area)
            helper.openRawDrawing()
        }
    }

    private fun setArea(area: PenArea) {
        helper.setLimitRect(mutableListOf(area.limit.toRect())).setExcludeRect(listOf(area.exclude.toRect()))
        areaSet = area
    }

    override fun closeSession() = timed("closeRawDrawing") { helper.closeRawDrawing() }

    private fun setStroke(stroke: LiveStroke) {
        helper.setStrokeStyle(stroke.style)?.setStrokeWidth(stroke.width)?.setStrokeColor(stroke.color)
        when (stroke.style) {
            StrokeStyle.DASH -> Device.currentDevice().setStrokeParameters(stroke.style, DASH_PARAMS)
            StrokeStyle.SQUARE_PEN -> setCalligraphyNib(stroke.width)
        }
    }

    /** See [enableNativeEraser]. */
    fun enableEraserTrack(eraser: Eraser) =
        timed("enableEraserTrack($eraser)") { enableNativeEraser(helper, eraser) }

    /**
     * The eraser track's colour. The eraser channel carries no colour of its own; the firmware
     * paints the track with the global stroke colour, so this is set when an erase begins.
     */
    fun setEraserTrackColor() =
        timed("setStrokeColor(eraser track)") { helper.setStrokeColor(ERASER_INDICATOR_COLOR) }
}

/**
 * Runs one SDK call and logs it with its duration. Some of these calls are slow on a BOOX (setting
 * up the surface took 50+ ms on a Note 4c), and the log shows which and how often.
 */
private inline fun timed(call: String, verbose: Boolean = false, block: () -> Unit) {
    val start = System.nanoTime()
    block()
    val message = "$call: %.1f ms".format((System.nanoTime() - start) / 1e6)
    if (verbose) log.v(message) else log.d(message)
}

/**
 * Turns on the firmware's track for the side-button eraser, in the style of the current eraser. The
 * style's width is set here, before any erase: set when an erase begins, it would come after the
 * firmware has read the style, and the first erase after a thin pen would draw a thin track.
 * Wrapped in try/catch: not every device or firmware supports it.
 */
private fun enableNativeEraser(touchHelper: TouchHelper, eraser: Eraser) {
    try {
        when (eraser) {
            // Lasso/select erase: a dotted outline.
            Eraser.SELECT, Eraser.TRIM -> {
                Device.currentDevice().setStrokeParameters(StrokeStyle.DASH, DASH_PARAMS)
                touchHelper.setEraserRawDrawingEnabled(true, StrokeStyle.DASH)
            }
            // Drag/pen erase: the wide marker track, width from its own params.
            Eraser.PEN -> {
                Device.currentDevice().setStrokeParameters(
                    StrokeStyle.SOFT_ERASER,
                    floatArrayOf(ERASER_STROKE_WIDTH, ERASER_STROKE_PARAM1, ERASER_STROKE_PARAM2)
                )
                touchHelper.setEraserRawDrawingEnabled(true, StrokeStyle.SOFT_ERASER)
            }
        }
    } catch (t: Throwable) {
        log.w("setEraserRawDrawingEnabled not supported on this device: ${t.message}")
    }
}

/**
 * Sets the firmware's live square-pen (calligraphy) nib angle, so the ink drawn while writing
 * matches Notable's dry render (NeoSquarePenWrapper). Without it the firmware uses its
 * default nib angle and the stroke visibly rotates on pen-up. The style's parameters:
 * params[1] = width (at most 10), params[2] = angle.
 */
private fun setCalligraphyNib(strokeWidth: Float) {
    try {
        val params = Device.currentDevice().getStrokeParameters(StrokeStyle.SQUARE_PEN) ?: return
        if (params.size < 3) return
        params[1] = strokeWidth.coerceAtMost(10f)
        params[2] = CALLIGRAPHY_NIB_DEGREES
        Device.currentDevice().setStrokeParameters(StrokeStyle.SQUARE_PEN, params)
    } catch (t: Throwable) {
        log.w("The live calligraphy nib is not supported on this device: ${t.message}")
    }
}
