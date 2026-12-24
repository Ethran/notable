package com.ethran.notable.editor.canvas

import android.os.SystemClock
import androidx.annotation.MainThread
import com.ethran.notable.utils.checkMainThread
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration.Companion.milliseconds

private val rawDrawingLog = ShipBook.getLogger("RawDrawing")

/** An idle canvas retries a failed write this often, this many times in a row. */
private const val RECOVERY_MS = 500L
private const val RECOVERY_ATTEMPTS = 5

/**
 * Owns one canvas surface: what it shows (the page or a preview [P]) and whether the Onyx pen
 * draws. Events only note what changed and ask for a pass; one [pass] runs after the main-thread
 * task they came in. Apart from opening and closing the session, only a pass writes the surface or
 * switches the pen, so these rules hold whatever the order of events, and changes that come together
 * are shown in one post:
 * - The pen is on or off as a whole (input and firmware render together) and no page write runs
 *   under it. A change of the page ends the pen ([endPen]), which shows the change together with the
 *   strokes only the firmware shows. The pen comes back [pauseMillis] after the last post. With the
 *   pen already off (a popup closing), it comes back right after the post.
 * - While the page moves ([pageMoving], a scroll, pan or zoom) the pen is off. It comes back
 *   [pauseMillis] after the page has settled.
 * - While a preview is shown ([showPreview] until [endPreview] by its owner or a later one) the
 *   page is not written and the pen is off; afterwards the whole page is shown.
 * - A failed write keeps its area stale and the pen off. It is retried every [RECOVERY_MS], at most
 *   [RECOVERY_ATTEMPTS] times, then the pen comes back anyway. A new surface, a new preview owner
 *   and the end of a preview start a fresh run of retries. A post after a failure settles like a
 *   write under the pen.
 * - Without a session nothing is written; a new session shows the whole page.
 *
 * @param drawingWanted whether the user wants the pen to draw now (`ToolbarUiState.isDrawing`).
 * @param configurePen eraser channel and pen style; run after every [PenDevice.resetPenDefaults].
 * @param postToSurface draws an area (null: all) of the page or a preview and posts it; returns
 *   whether it was posted. Forced: the post reaches the panel while raw drawing owns the screen.
 * @param pauseMillis how long the pen stays off after a post, so that the post reaches the panel;
 *   less after a quick change ([showPage]).
 */
@MainThread
class RawDrawingController<P : Any>(
    private val pen: PenDevice,
    private val drawingWanted: () -> Boolean,
    private val configurePen: () -> Unit,
    private val postToSurface: (area: ScreenArea?, preview: P?, force: Boolean) -> Boolean,
    private val timer: MainTimer,
    private val pauseMillis: (quick: Boolean) -> Long,
    private val checkThread: () -> Unit = { checkMainThread("RawDrawingController") },
    private val log: (String) -> Unit = { rawDrawingLog.d(it) },
) {
    // --- What the SDK was told ---

    private var sessionOpen = false

    /** The pen draws: input and render on (what the SDK was last told). */
    var enabled = false
        private set

    // --- What the surface should show, and what is still to write ---

    /** A preview owns the surface (QuickNav); null: the page does. */
    private var preview: Preview<P>? = null

    /** Page area not known to be on the panel. null: none. */
    private var pageStale: Stale? = null

    /**
     * Strokes drawn since the pen came on: only the firmware shows them, so the end of the pen posts
     * them too. null: none.
     */
    private var firmwareInk: Stale? = null

    /** The page changes reported now are strokes the pen made ([drawnByPen]). */
    private var drawingInk = false

    // --- Timing ---

    /** The pen stays off until this: a post is on its way to the panel. */
    private var penOffUntil = 0L

    /** The page is being panned or zoomed: the pen stays off. */
    private var pageMoving = false

    /** What changed is a small area: the pen comes back sooner. */
    private var quickChange = false

    /** Failed writes in a row since the last successful one, one per [pass] at most. */
    private var failures = 0

    /** A write failed in the current pass: the surface is not taking posts, so no more tries. */
    private var failedThisPass = false
    private var cancelWake: (() -> Unit)? = null

    /** A pass is due after the current main-thread task. */
    private var passRequested = false

    // For the log: what asked for the pass, and what it did.
    private val triggers = linkedSetOf<String>()
    private val steps = mutableListOf<String>()

    // --- Events ---

    /**
     * The surface was created or resized, or the toolbar moved: recreates the session over the new
     * drawing area. The whole page (or the preview) is shown again, then the pen comes back on.
     */
    fun rebuildSession() {
        checkThread()
        pen.setDrawingEnabled(false)
        pen.closeSession()
        pen.openSession()
        sessionOpen = true
        newSurface()
        requestPass("session rebuilt")
    }

    /** The surface was destroyed. Nothing is written until [rebuildSession]. */
    fun closeSession() {
        checkThread()
        pen.setDrawingEnabled(false)
        pen.closeSession()
        sessionOpen = false
        newSurface()
        requestPass("session closed")
    }

    /**
     * One of [drawingWanted]'s inputs changed (a popup, focus, a selection): applies it, and shows
     * the whole page again, since what the panel shows may be stale.
     */
    fun drawingConditionsChanged() {
        checkThread()
        markPage(Stale.Whole)
        requestPass("drawing conditions changed")
    }

    /**
     * The page starts [moving] (a scroll, pan or zoom), or has settled: drawn where it stays, so that
     * change has been reported by now ([pageChanged]). While it moves the pen is off, and it comes
     * back only [pauseMillis] after the end: a post the pen comes on under is lost.
     */
    fun pageMoving(moving: Boolean) {
        checkThread()
        if (moving == pageMoving) return
        pageMoving = moving
        if (!moving) holdPen()
        requestPass(if (moving) "page moving" else "page settled")
    }

    /** [area] of the page (null: all of it) changed: it is shown as soon as the page owns the surface. */
    fun pageChanged(area: ScreenArea?) {
        checkThread()
        // With the pen on, the firmware shows its strokes until it ends. If the pen went off before a
        // stroke was handled, the page was posted without it: shown like any other change.
        if (drawingInk && enabled) {
            firmwareInk = firmwareInk with Stale.of(area)
            return
        }
        markPage(Stale.of(area))
        requestPass("page changed")
    }

    /** Runs [draw], which puts a stroke the pen made into the page: the firmware shows it already. */
    fun drawnByPen(draw: () -> Unit) {
        checkThread()
        drawingInk = true
        try {
            draw()
        } finally {
            drawingInk = false
        }
    }

    /**
     * The pen's own track over [area] has done its work: an eraser's, a lasso's, that of a stroke
     * dropped. The page doesn't have it, so showing the page there clears it. With the pen off it is
     * gone already. [quick]: a small change comes with it, the pen comes back sooner.
     */
    fun clearTrack(area: ScreenArea, quick: Boolean = false) {
        checkThread()
        if (!enabled) return
        markPage(Stale.Part(area))
        if (quick) quickChange = true
        requestPass("clear track")
    }

    /**
     * [owner] (a QuickNav scrub) shows [preview], a picture of page [target], over the whole
     * surface until it calls [endPreview]; the pen is off meanwhile. A later owner takes the
     * surface over.
     */
    fun showPreview(owner: Int, target: String, preview: P) {
        checkThread()
        // A new owner gets its own retries; later previews of the same owner share them.
        if (owner != this.preview?.owner) failures = 0
        this.preview = Preview(owner, target, preview)
        requestPass("show preview")
    }

    /** Keeps a posted preview of [target] on the surface under [owner]. */
    internal fun retainPreview(owner: Int, target: String): Boolean {
        checkThread()
        val shown = preview ?: return false
        if (!shown.shown || shown.target != target || shown.owner > owner) return false
        shown.owner = owner
        return true
    }

    /**
     * The preview of [upToOwner] or of any earlier owner (one kept up while its page opens) ends,
     * and the whole page is shown again; a later [showPreview] by the same owner shows one again.
     * Returns false, doing nothing, if no such preview owns the surface (none was shown, or a later
     * owner's is). Owners are increasing (scrub ids).
     */
    fun endPreview(upToOwner: Int): Boolean {
        checkThread()
        val shown = preview ?: return false
        if (shown.owner > upToOwner) return false
        preview = null
        failures = 0
        markPage(Stale.Whole)
        requestPass("end preview")
        return true
    }

    // --- Every write and every pen switch ---

    /** Asks for a [pass] after the current main-thread task. */
    private fun requestPass(trigger: String) {
        triggers += trigger
        if (passRequested) return
        passRequested = true
        val _ = timer.schedule(0) { pass() } // nothing cancels it
    }

    /**
     * Brings the surface and the pen to what the events noted, in this order: ends the pen if
     * something has to be shown or it is not wanted, writes what the surface still lacks, turns the
     * pen back on if allowed. Then sets a timer for the next deadline (a pause ending, a retry).
     */
    private fun pass() {
        passRequested = false
        cancelWake?.invoke()
        cancelWake = null
        failedThisPass = false
        var wake: Long? = null
        if (sessionOpen) {
            if (enabled && (!penAllowed() || pageStale != null)) endPen()
            if (!enabled) writeContent()
            // The page is on the panel, or recovery gave up on it (the pen should not stay off).
            val pageReadyOrRetriesExhausted = pageStale == null || failures > RECOVERY_ATTEMPTS
            if (!enabled && penAllowed() && pageReadyOrRetriesExhausted) turnPenOn()
            wake = scheduleWake()
        }
        quickChange = false
        if (steps.isNotEmpty()) log("${triggers.joinToString()}: ${steps.joinToString("; ")} -> ${state(wake)}")
        triggers.clear()
        steps.clear()
    }

    /** The pen may draw now: wanted, the page owns the surface, nothing is settling. */
    private fun penAllowed() =
        preview == null && !pageMoving && timer.nowMillis >= penOffUntil && drawingWanted()

    /**
     * Blocks the pen's input, forces a post of what changed and of the strokes only the firmware
     * shows through the screen it holds, then exits raw drawing. That clears the firmware's layer, so
     * what the page doesn't have, such as an eraser's track, goes with the same post.
     */
    private fun endPen() {
        val lacking = firmwareInk?.let { pageStale with it } ?: pageStale
        // Under a preview the page is not written; the end of the preview shows all of it.
        if (preview == null && lacking != null) {
            pen.setInputEnabled(false)
            val pushed = write(lacking.area, null, force = true)
            pageStale = if (pushed) null else lacking
            steps += "page ${if (pushed) "forced through" else "push FAILED"} ${lacking.area ?: "whole"}"
            holdPen()
        }
        pen.setDrawingEnabled(false)
        enabled = false
        firmwareInk = null
        steps += "pen off"
    }

    private fun turnPenOn() {
        pen.resetPenDefaults()
        configurePen()
        pen.setInputEnabled(true)
        pen.setRenderEnabled(true)
        enabled = true
        steps += "pen on"
    }

    /** Writes what the surface still lacks; the pen is off by now. */
    private fun writeContent() {
        if (failedThisPass) return
        val current = preview
        if (current == null) {
            writePage()
        } else if (!current.shown) {
            current.shown = write(null, current.bitmap, force = false)
            steps += "preview ${if (current.shown) "shown" else "FAILED"}"
        }
    }

    /** A plain post of the stale page area. A post during a pause, or after a failure, pauses. */
    private fun writePage() {
        val stale = pageStale ?: return
        // Read before the write, which resets it.
        val afterFailure = failures > 0
        if (!write(stale.area, null, force = false)) {
            steps += "page post FAILED ${stale.area ?: "whole"}"
            return
        }
        pageStale = null
        if (afterFailure || timer.nowMillis < penOffUntil) holdPen()
        steps += "page posted ${stale.area ?: "whole"}"
    }

    /** Keeps the pen off until what was just posted is on the panel. */
    private fun holdPen() {
        penOffUntil = max(penOffUntil, timer.nowMillis + pauseMillis(quickChange))
    }

    /** A new surface (or none) shows nothing yet: the whole page, or the preview, is to write. */
    private fun newSurface() {
        enabled = false // closing or opening a session clears the SDK's flags
        preview?.shown = false
        firmwareInk = null
        failures = 0
        markPage(Stale.Whole)
    }

    /** Every write goes through here: counts failures for the recovery wake, one per pass. */
    private fun write(area: ScreenArea?, preview: P?, force: Boolean): Boolean {
        val ok = postToSurface(area, preview, force)
        if (ok) {
            failures = 0
        } else if (!failedThisPass) {
            failures++
            failedThisPass = true
        }
        return ok
    }

    private fun markPage(stale: Stale) {
        pageStale = pageStale with stale
    }

    /**
     * Wakes for the end of a pause, or to retry a failed write while recovery lasts. Returns when
     * ([MainTimer.nowMillis]); null: no wake.
     */
    private fun scheduleWake(): Long? {
        val now = timer.nowMillis
        val lacking = pageStale != null || preview?.shown == false
        val pauseEnd = penOffUntil.takeIf { it > now }
        val retryAt = (now + RECOVERY_MS).takeIf { lacking && failures in 1..RECOVERY_ATTEMPTS }
        val next = listOfNotNull(pauseEnd, retryAt).minOrNull() ?: return null
        cancelWake = timer.schedule(next - now) {
            cancelWake = null
            triggers += "timer"
            pass()
        }
        return next
    }

    /** For the log: the pen's state, why it is off (not wanted, a pause, a preview), the [wake]. */
    private fun state(wake: Long?): String {
        val now = timer.nowMillis
        val surface = when (preview?.shown) {
            null -> "page"
            true -> "preview"
            false -> "preview pending"
        }
        return "pen=${if (enabled) "on" else "off"}, wanted=${drawingWanted()}, " +
            "pause=${max(0L, penOffUntil - now)} ms, open=$sessionOpen, surface=$surface, " +
            "page stale=${pageStale ?: "none"}, failures=$failures, " +
            "wake=${wake?.let { "in ${it - now} ms" } ?: "none"}"
    }

    /** A preview of page [target] on the surface, shown by [owner] (a QuickNav scrub). */
    private class Preview<P>(var owner: Int, val target: String, val bitmap: P) {
        /** [bitmap] is on the surface. */
        var shown = false
    }
}

/** An area of the surface in screen pixels (Android's Rect, without the Android dependency). */
data class ScreenArea(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun union(other: ScreenArea) = ScreenArea(
        min(left, other.left), min(top, other.top), max(right, other.right), max(bottom, other.bottom)
    )

    override fun toString() = "[$left,$top][$right,$bottom]"
}

/** Part of the surface still to write: all of it, or one area. */
private sealed interface Stale {
    /** For the writer: null means all of it. */
    val area: ScreenArea?

    data object Whole : Stale {
        override val area: ScreenArea? get() = null
    }

    data class Part(override val area: ScreenArea) : Stale

    companion object {
        fun of(area: ScreenArea?): Stale = area?.let { Part(it) } ?: Whole
    }
}

/** This and [other] together; null is nothing. */
private infix fun Stale?.with(other: Stale): Stale = when {
    this == null -> other
    this is Stale.Part && other is Stale.Part -> Stale.Part(area.union(other.area))
    else -> Stale.Whole
}

/** Runs actions later on the main thread. */
interface MainTimer {
    /** The current time on the clock [schedule] counts in. */
    val nowMillis: Long

    /** Runs [action] after [delayMillis]; the returned function cancels it. */
    fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit
}

/** A [MainTimer] on [scope], which must run on the main thread; cancelled with it. */
class ScopeMainTimer(private val scope: CoroutineScope) : MainTimer {
    override val nowMillis get() = SystemClock.uptimeMillis()

    override fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit {
        val job = scope.launch {
            delay(delayMillis.milliseconds)
            action()
        }
        return { job.cancel() }
    }
}
