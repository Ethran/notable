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

/** A post needs about this long to the panel (measured on a Note Air 4C). */
private const val PANEL_MS = 165L

/**
 * Owns one canvas surface: what it shows (the page or a preview [P]) and whether the Onyx pen
 * draws. Events only record what is wanted and call [applyState]. Apart from opening and closing
 * the session, only [applyState] writes the surface or switches the pen, so these rules hold
 * whatever the order of events:
 * - The pen is on or off as a whole (input and firmware render together) and no page write runs
 *   under it. A write while the pen is on turns it off; it comes back [postSettleMillis] after
 *   the last post. With the pen already off (a popup closing), it comes back right after the post.
 * - After the first post of another page (or of this one over something else: a preview, a new
 *   surface) the pen stays off for [panelMillis], until the page is on the panel. A touch before
 *   that loses the post, and the ink goes to a page nobody sees.
 * - [showPageIfChanged] posts nothing if the surface shows the very same picture already: nobody
 *   would see a difference, and the post would turn the pen off.
 * - Once the pen has touched ([penTouched]), only ink reaches the panel until the pen is off. A page
 *   posted under it then waits on the surface, so it is posted again once the pen is off.
 * - While the page moves ([pageMoving], a scroll, pan or zoom) the pen is off. Once it settles,
 *   the whole page is posted and the pen comes back [postSettleMillis] after that post.
 * - An erase commit pushes the erased area and the strokes only the firmware shows, exits raw
 *   drawing, and keeps the pen off for [eraseSettleMillis].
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
 * @param pagePicture what a post of the whole page would show now.
 * @param pageShown run when the whole page, as it is now, is on the surface: posted, or there already.
 */
@MainThread
class RawDrawingController<P : Any>(
    private val pen: PenDevice,
    private val drawingWanted: () -> Boolean,
    private val configurePen: () -> Unit,
    private val postToSurface: (area: ScreenArea?, preview: P?, force: Boolean) -> Boolean,
    private val pagePicture: () -> PagePicture,
    private val pageShown: () -> Unit,
    private val timer: MainTimer,
    private val postSettleMillis: () -> Long,
    private val eraseSettleMillis: (areaErase: Boolean) -> Long,
    private val panelMillis: Long = PANEL_MS,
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

    /** The [pagePicture] on the panel, or on its way there. null: the panel may show something else. */
    private var shownPicture: PagePicture? = null

    /**
     * Strokes drawn since raw drawing was last exited: only the firmware shows them, so an erase
     * commit pushes them with the erased area before exiting. null: none.
     */
    private var firmwareInk: ScreenArea? = null

    /** The pen has touched since it came on: until it is off, only ink reaches the panel. */
    private var onlyInkShows = false

    // --- Timing ---

    /** The pen stays off until this: a post or an erase commit is settling. */
    private var penOffUntil = 0L

    /**
     * The pen stays off until this too: another page is on its way to the panel. A post meanwhile,
     * such as of what the load has drawn, doesn't make it wait longer, unlike during [penOffUntil].
     */
    private var onPanelAt = 0L

    /** The page is being panned or zoomed: the pen stays off. */
    private var pageMoving = false

    /** The next page post is a new view of the page: the pen comes back only once it has settled. */
    private var settleNextPost = false

    /** Failed writes in a row since the last successful one, one per [applyState] at most. */
    private var failures = 0

    /** A write failed in the current pass: the surface is not taking posts, so no more tries. */
    private var failedThisPass = false
    private var cancelWake: (() -> Unit)? = null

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
        enabled = false // openSession cleared the SDK's flags
        newSurface()
        steps += "session opened"
        applyState("session rebuilt")
    }

    /** The surface was destroyed. Nothing is written until [rebuildSession]. */
    fun closeSession() {
        checkThread()
        pen.setDrawingEnabled(false)
        pen.closeSession()
        sessionOpen = false
        enabled = false
        newSurface()
        steps += "session closed"
        applyState("session closed")
    }

    /**
     * One of [drawingWanted]'s inputs changed (a popup, focus, a selection): applies it, and shows
     * the whole page again, since what the panel shows may be stale.
     */
    fun drawingConditionsChanged() {
        checkThread()
        markPage(Stale.Whole)
        applyState("drawing conditions changed")
    }

    /**
     * The page starts [moving] (a scroll, pan or zoom), or has settled. While it moves the pen is
     * off and the page is posted as it changes. Once it has settled the whole page is posted, a new
     * view of it, and the pen comes back only [postSettleMillis] after that post: a post the pen
     * comes on under is lost.
     */
    fun pageMoving(moving: Boolean) {
        checkThread()
        if (moving == pageMoving) return
        pageMoving = moving
        if (moving) {
            // Turning the pen off posts the page under it: that post settles too.
            if (enabled) holdPenFor(postSettleMillis())
        } else {
            markPage(Stale.Whole)
            settleNextPost = true
        }
        applyState(if (moving) "page moving" else "page settled")
    }

    /** Shows [area] of the page (null: all of it), now or as soon as the page owns the surface. */
    fun showPage(area: ScreenArea?) {
        checkThread()
        markPage(Stale.of(area))
        applyState("show page")
    }

    /**
     * [showPage] of the whole page, unless the surface shows it already. Not for a change beside the
     * page (the toolbar), which the pen may have to go off for, nor when the panel may show
     * something else than the surface.
     */
    fun showPageIfChanged() {
        checkThread()
        if (shownPicture == pagePicture()) {
            pageShown() // it may have loaded since the post, and the pen waits for that
            steps += "page unchanged"
        } else {
            markPage(Stale.Whole)
        }
        applyState("show page")
    }

    /**
     * [owner] (a QuickNav scrub) shows [preview], a picture of page [target], over the whole
     * surface until it calls [endPreview]; the pen is off meanwhile. A later owner takes the
     * surface over. Returns whether the preview is on the surface now (if not, it is retried).
     */
    fun showPreview(owner: Int, target: String, preview: P): Boolean {
        checkThread()
        // A new owner gets its own retries; later previews of the same owner share them.
        if (owner != this.preview?.owner) failures = 0
        val next = Preview(owner, target, preview)
        this.preview = next
        applyState("show preview")
        return next.shown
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
        applyState("end preview")
        return true
    }

    /**
     * Commits an erase over [area] (null: all of it), run by [applyState]: block input, push the
     * erased area while frozen, exit raw drawing (which clears the eraser track and scribble ink),
     * and keep the pen off while the panel settles. With the pen off there is nothing to clear:
     * the area is just shown. Call after the page bitmap is repainted.
     */
    fun commitErase(area: ScreenArea?, areaErase: Boolean) {
        checkThread()
        if (enabled) {
            applyState("erase commit", PendingErase(area, eraseSettleMillis(areaErase)))
        } else {
            markPage(Stale.of(area))
            applyState("erase commit")
        }
    }

    /** The pen touched the screen to draw or erase. */
    fun penTouched() {
        checkThread()
        if (enabled) {
            onlyInkShows = true
        } else {
            // It touched before it went off, and only now is that handled: a page posted in between
            // was under its ink.
            steps += "touched before the pen went off"
            shownPicture = null
            showPage(null)
        }
    }

    /**
     * A pen stroke over [area] is in the page bitmap. With the pen on, the firmware shows it until
     * raw drawing is exited; otherwise (the pen went off before the stroke was handled, so the
     * page was posted without it) it is shown like any page change.
     */
    fun strokeDrawn(area: ScreenArea) {
        checkThread()
        if (enabled) {
            firmwareInk = firmwareInk?.union(area) ?: area
        } else {
            markPage(Stale.Part(area))
            applyState("stroke")
        }
    }

    // --- Every write and every pen switch ---

    /**
     * Brings the surface and the pen to what the events asked for, in this order: commits a
     * pending erase, turns the pen off if a write needs it, writes what the surface lacks, turns
     * the pen back on if allowed. Then sets a timer for the next deadline (a hold ending, a retry).
     */
    private fun applyState(trigger: String, erase: PendingErase? = null) {
        cancelWake?.invoke()
        cancelWake = null
        failedThisPass = false
        var wake: Long? = null
        if (sessionOpen) {
            erase?.let { commitPendingErase(it) }
            if (enabled && !penAllowed()) turnPenOff()
            if (enabled && pageStale != null) {
                // A write under the pen: off for the post, back once it has settled.
                turnPenOff()
                holdPenFor(postSettleMillis())
            }
            writeContent()
            // The page is on the panel, or recovery gave up on it (the pen should not stay off).
            val pageReadyOrRetriesExhausted = pageStale == null || failures > RECOVERY_ATTEMPTS
            if (!enabled && penAllowed() && pageReadyOrRetriesExhausted) turnPenOn()
            wake = scheduleWake()
        }
        if (steps.isNotEmpty()) {
            log("$trigger: ${steps.joinToString("; ")} -> ${state(wake)}")
            steps.clear()
        }
    }

    /** The pen may draw now: wanted, the page owns the surface, nothing is settling. */
    private fun penAllowed() =
        preview == null && !pageMoving && timer.nowMillis >= holdEnd() && drawingWanted()

    /** When nothing keeps the pen waiting any more. */
    private fun holdEnd() = max(penOffUntil, onPanelAt)

    private fun commitPendingErase(erase: PendingErase) {
        // Exiting raw drawing clears the strokes only the firmware shows, so the push covers them.
        val area = erase.area?.let { erased -> firmwareInk?.union(erased) ?: erased }
        pen.setInputEnabled(false)
        val pushed = write(area, null, force = true)
        if (!pushed) markPage(Stale.of(area))
        exitRawDrawing()
        holdPenFor(erase.settleMillis)
        steps += "erase commit ${area ?: "whole"} " +
            "(${if (pushed) "pushed" else "push FAILED"}), settle ${erase.settleMillis} ms"
    }

    /** Freezes the render, shows the whole page, then exits raw drawing: no stroke blinks. */
    private fun turnPenOff() {
        pen.setRenderEnabled(false)
        if (preview == null) {
            markPage(Stale.Whole)
            writePage()
        }
        exitRawDrawing()
        steps += "pen off"
    }

    /**
     * `setRawDrawingEnabled(false)`: input and render off; the firmware layer and every stroke only
     * it showed are cleared.
     */
    private fun exitRawDrawing() {
        pen.setDrawingEnabled(false)
        enabled = false
        firmwareInk = null
        onlyInkShows = false
        // Back in a later task at the earliest: a touch from before may still wait to be handled.
        onPanelAt = max(onPanelAt, timer.nowMillis + 1)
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
        val current = preview
        if (current == null) {
            writePage()
        } else if (!current.shown) {
            current.shown = write(null, current.bitmap, force = false)
            steps += "preview ${if (current.shown) "shown" else "FAILED"}"
        }
    }

    /** A plain post of the stale page area. A post during a hold, or after a failure, holds. */
    private fun writePage() {
        val stale = pageStale ?: return
        if (failedThisPass) return
        // Read before the write, which resets it.
        val afterFailure = failures > 0
        if (!write(stale.area, null, force = false)) {
            steps += "page post FAILED ${stale.area ?: "whole"}"
            return
        }
        // Under ink the post still waits on the surface: writeContent posts it again, with the pen off.
        if (!onlyInkShows) pageStale = null
        if (afterFailure || settleNextPost || timer.nowMillis < penOffUntil) holdPenFor(postSettleMillis())
        settleNextPost = false
        steps += "page posted ${stale.area ?: "whole"}"
    }

    /** Keeps the pen off for at least [millis] from now. */
    private fun holdPenFor(millis: Long) {
        penOffUntil = max(penOffUntil, timer.nowMillis + millis)
    }

    /** A new surface (or none) shows nothing yet: the whole page, or the preview, is to write. */
    private fun newSurface() {
        preview?.shown = false
        shownPicture = null
        firmwareInk = null
        onlyInkShows = false
        failures = 0
        markPage(Stale.Whole)
    }

    /**
     * Every write goes through here: counts failures for the recovery wake, one per pass, and notes
     * the page's picture if the panel gets it whole.
     */
    private fun write(area: ScreenArea?, preview: P?, force: Boolean): Boolean {
        val picture = pagePicture()
        val ok = postToSurface(area, preview, force)
        val pageToPanel = ok && area == null && preview == null && (force || !onlyInkShows)
        if (pageToPanel) {
            if (picture.pageId != shownPicture?.pageId) onPanelAt = timer.nowMillis + panelMillis
            pageShown()
        }
        shownPicture = if (pageToPanel) picture else null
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
     * Wakes for the end of a hold, or to retry a failed write while recovery lasts. Returns when
     * ([MainTimer.nowMillis]); null: no wake.
     */
    private fun scheduleWake(): Long? {
        val now = timer.nowMillis
        val lacking = pageStale != null || preview?.shown == false
        val holdEnd = holdEnd().takeIf { it > now }
        val retryAt = (now + RECOVERY_MS).takeIf { lacking && failures in 1..RECOVERY_ATTEMPTS }
        val next = listOfNotNull(holdEnd, retryAt).minOrNull()
        if (next == null) return null
        cancelWake = timer.schedule(next - now) {
            cancelWake = null
            applyState("timer")
        }
        return next
    }

    /** For the log: the pen's state, why it is off (not wanted, a hold, a preview), the [wake]. */
    private fun state(wake: Long?): String {
        val now = timer.nowMillis
        val surface = when (preview?.shown) {
            null -> "page"
            true -> "preview"
            false -> "preview pending"
        }
        return "pen=${if (enabled) "on" else "off"}, wanted=${drawingWanted()}, " +
            "hold=${max(0L, holdEnd() - now)} ms, open=$sessionOpen, surface=$surface, " +
            "page stale=${pageStale ?: "none"}, failures=$failures, " +
            "wake=${wake?.let { "in ${it - now} ms" } ?: "none"}"
    }

    /** A preview of page [target] on the surface, shown by [owner] (a QuickNav scrub). */
    private class Preview<P>(var owner: Int, val target: String, val bitmap: P) {
        /** [bitmap] is on the surface. */
        var shown = false
    }

    private class PendingErase(val area: ScreenArea?, val settleMillis: Long)
}

/** What a post of the whole page [pageId] shows. The same [look] means the same picture. */
data class PagePicture(val pageId: String, val look: Any)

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
