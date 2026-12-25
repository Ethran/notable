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

/**
 * How long the pen stays off after a post, or after the UI changed while it was off: the tap of a pen
 * that closes a menu takes up to 300 ms, and must not leave a mark. The panel draws longer on a
 * picture (measured on a BOOX in colour: until 430 to 650 ms after the post). A stroke that begins
 * meanwhile can leave greys a little too light.
 */
internal const val PEN_PAUSE_MS = 300L

/**
 * After this long a picture is safe. A touch in the first 120 ms after its post loses it, and what
 * the UI changes is posted a frame later.
 */
internal const val PICTURE_SAFE_MS = 200L

/**
 * How long after its rough picture the page follows as it is. Measured on a BOOX: with 100 to 250 ms
 * between them, the ink that went away leaves no ghost.
 */
internal const val FINISH_MS = 150L

/** A pen lifted for this long rests: nobody is in the middle of a word. */
internal const val PEN_REST_MS = 1_000L

/** In how many steps ghosts fade out ([RawDrawingController.fadeGhosts]), and how long each one shows. */
internal const val FADE_STEPS = 16
internal const val FADE_STEP_MS = 250L

/** Ghosts wait for this much quiet: after a scroll the pen often comes sooner. */
internal const val FADE_QUIET_MS = 2_000L

/** An idle canvas retries a failed write this often, this many times in a row. */
private const val RECOVERY_MS = 500L
private const val RECOVERY_ATTEMPTS = 5

/**
 * Owns one canvas surface: what it shows (the page or a preview [P]) and whether the Onyx pen
 * draws. Events only note what changed and ask for a pass; one [pass] runs after the main-thread
 * task they came in. Apart from closing the session, only a pass writes the surface or switches the
 * pen, so these rules hold whatever the order of events, and changes that come together are shown
 * in one post:
 * - The pen is on or off as a whole (input and firmware render together).
 * - From its first touch ([penTouched]) the panel takes nothing but ink, until a post is forced
 *   through or the pen goes off. The strokes only the firmware shows are part of that post, or they
 *   would be gone. A pen that has touched nothing holds nothing up.
 * - The pen stays on when part of the page changes (an erased stroke, an undo), when the UI does
 *   ([uiChanged]) and when it gets another tool ([penSetup]), or the next stroke would lose its
 *   beginning. All this is shown, and the tool changed, as soon as the pen is off the screen
 *   ([showUnderPen]).
 * - What changes on the page with the pen on is shown twice: at once, but rough, in black and white,
 *   and [FINISH_MS] later as it is, or once the pen has rested if it comes down before. Shown only
 *   as it is, the ink that the firmware has drawn and that is now gone would leave a ghost.
 * - Another page is shown twice as well, for the same reason ([pageReplaced]).
 * - Ghosts fade out in some seconds, without a flash, once nothing has happened for [FADE_QUIET_MS]
 *   ([fadeGhosts]). Whatever happens meanwhile takes the dots off the page at once; the rest of the
 *   steps follow later.
 * - It goes off when it is not wanted (a menu, a moving page), when it is to work on another area
 *   (the toolbar opens), and when the whole page changes: nobody should write on a page that is not
 *   there yet. It comes back [PEN_PAUSE_MS] after the last post and the last change of the UI, or
 *   as soon as it comes near the screen ([penNear]).
 * - What nobody waits for ([canWait]: a sharper background, a message) is shown once the pen has
 *   rested for [PEN_REST_MS], or with whatever is shown first. So is a picture that a touch has
 *   lost, by coming within [PICTURE_SAFE_MS]. A full refresh ([refreshDue]) waits for the same.
 * - While a preview is shown ([showPreview] until [endPreview] by its owner or a later one) the
 *   page is not written and the pen is off; afterwards the whole page is shown.
 * - A failed write keeps its area stale and the pen off. It is retried every [RECOVERY_MS], at most
 *   [RECOVERY_ATTEMPTS] times, then the pen comes back anyway. A new surface, a new preview owner
 *   and the end of a preview start a fresh run of retries. A post after a failure settles like a
 *   write under the pen.
 * - Without a session nothing is written; a new session shows the whole page.
 *
 * @param drawingWanted whether the pen may draw now: the user wants to, and the page is ready for it.
 * @param penSetup how the pen should draw now, and where.
 * @param postToSurface draws an area (null: all) of the page or a preview and posts it; returns
 *   whether it was posted. Forced: the post reaches the panel while raw drawing owns the screen.
 *   Rough: only what is black or white, the rest stays as it was. Dots: the page under those of a
 *   step of fading ghosts out.
 * @param keepOld keeps what the page shows in an area, for a rough post after it has changed.
 * @param markNew what the page shows in an area (null: all of it) is new to the panel, for a rough post.
 * @param onHold the pen begins or ends to hold the screen, so that the panel takes nothing but ink.
 * @param refreshDue whether a full refresh of the screen waits for that end.
 * @param fastRefresh whether fast refresh is on: everything is rough then, and sooner than otherwise.
 */
@MainThread
class RawDrawingController<P : Any>(
    private val pen: PenDevice,
    private val drawingWanted: () -> Boolean,
    private val penSetup: () -> PenSetup,
    private val postToSurface: (area: ScreenArea?, preview: P?, force: Boolean, rough: Boolean, dots: Int?) -> Boolean,
    private val keepOld: (area: ScreenArea) -> Unit,
    private val markNew: (area: ScreenArea?) -> Unit,
    private val timer: MainTimer,
    private val onHold: (Boolean) -> Unit = {},
    private val refreshDue: () -> Boolean = { false },
    private val fastRefresh: () -> Boolean = { false },
    private val checkThread: () -> Unit = { checkMainThread("RawDrawingController") },
    private val log: (String) -> Unit = { rawDrawingLog.d(it) },
) {
    // --- What the SDK was told ---

    private var sessionOpen = false

    /** What the pen was given last. */
    private var setup: PenSetup? = null

    /** An erase has changed the pen's colour, for the track: the pen needs its [setup] again. */
    private var colorTaken = false

    /** The pen draws: input and render on (what the SDK was last told). */
    var enabled = false
        private set

    /** The pen has touched the screen since the last forced post: the panel takes nothing but ink. */
    private var touched = false
        set(value) {
            if (value != field) onHold(value)
            field = value
        }

    /** The pen is on the screen. */
    private var down = false

    /** From when on the pen rests, once it is lifted: what is late is shown then. */
    private var restsFrom = 0L

    // --- What the surface should show, and what is still to write ---

    /** There is a new surface: a session is to open over it. */
    private var newSurface = false

    /** A preview owns the surface (QuickNav); null: the page does. */
    private var preview: Preview<P>? = null

    /** Page area not known to be on the panel. null: none. */
    private var pageStale: Stale? = null

    /** Strokes only the firmware shows, to be part of the next post. null: none. */
    private var firmwareInk: Stale? = null

    /** A track as dark as ink is to go. The page never had it: a rough picture would leave it on greys. */
    private var darkTrack = false

    /** The UI around the page changed while the pen held the screen. */
    private var uiStale = false

    /** Page area that changed with the pen on, and can wait. null: none. */
    private var pageLate: Stale? = null

    /** The same for the UI. */
    private var uiLate = false

    /** Another page has taken the place of the one on the panel. */
    private var replaced = false

    /** The next step of fading ghosts out. null: there are none. */
    private var fadeStep: Int? = null

    /** The dots of a step are on the page. */
    private var dotted = false

    /** What the page changes reported now are. */
    private var reporting = Change.TO_SHOW

    // --- Timing ---

    /** The pen stays off until this: a post is on its way to the panel. */
    private var penOffUntil = 0L

    /** Another page is on the surface, rough so far: then it follows as it is. null: none. */
    private var finishFrom: Long? = null

    /** The next step of fading ghosts out comes then at the earliest. */
    private var fadeFrom = 0L

    /** The last picture is safe from then on: a touch before that loses it. */
    private var pictureSafeFrom = 0L

    /** The same for what the UI has changed. */
    private var uiSafeFrom = 0L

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
     * The surface was created or resized: a new session opens over it, the whole page (or the
     * preview) is shown, then the pen comes on.
     */
    fun openSession() {
        checkThread()
        newSurface = true
        requestPass("new surface")
    }

    /** The surface was destroyed. Nothing is written until [openSession]. */
    fun closeSession() {
        checkThread()
        newSurface = false
        dropSession()
    }

    /** [drawingWanted] may have changed. */
    fun drawingWantedChanged() {
        checkThread()
        requestPass("drawing wanted changed")
    }

    /**
     * The UI around the page changes (a menu, the toolbar), and maybe [drawingWanted] with it.
     * [canWait]: nobody waits for it, such as a message.
     */
    fun uiChanged(canWait: Boolean = false) {
        checkThread()
        if (touched) {
            if (canWait) uiLate = true else uiStale = true
        } else {
            // It shows by itself, unless the pen touches the screen too soon.
            uiSafeFrom = timer.nowMillis + PICTURE_SAFE_MS
            if (!enabled && !canWait) holdPen()
        }
        requestPass(if (canWait) "UI changed, can wait" else "UI changed")
    }

    /**
     * The pen, off now, comes near the page: it is turned on without waiting for the end of the
     * pause, so that a stroke loses nothing of its beginning. Only a page still on its way to the
     * panel is waited for: the pen would lose it, and write on the one before.
     */
    fun penNear() {
        checkThread()
        fadeFrom = timer.nowMillis + FADE_QUIET_MS
        val soonest = maxOf(timer.nowMillis, pictureSafeFrom)
        if (soonest >= penOffUntil && !dotted) return
        penOffUntil = minOf(penOffUntil, soonest)
        requestPass("pen near")
    }

    /** The pen went down on the page, to draw or, [erasing], with its side button or its other end. */
    fun penTouched(erasing: Boolean = false) {
        checkThread()
        // A late one: the pen's end has shown everything already.
        if (!enabled) return
        touched = true
        down = true
        if (erasing) colorTaken = true
        if (timer.nowMillis < pictureSafeFrom) pageLate = Stale.Whole
        if (timer.nowMillis < uiSafeFrom) uiLate = true
        // Both need the screen, and the ink on the page as it is.
        if (refreshDue() || fadeStep != null) uiLate = true
        putOffFade()
    }

    /** The pen left the screen, and what it did is in the page. */
    fun penLifted() {
        checkThread()
        down = false
        restsFrom = timer.nowMillis + PEN_REST_MS
        // What came while it was down.
        requestPass("pen lifted")
    }

    /** [area] of the page is about to change. */
    fun pageChanging(area: ScreenArea) {
        checkThread()
        if (!enabled) return
        if (reporting == Change.DRAWN_BY_PEN) markNew(area) else keepOld(area)
    }

    /** [area] of the page (null: all of it) changed: it is shown as soon as the page owns the surface. */
    fun pageChanged(area: ScreenArea?) {
        checkThread()
        val stale = Stale.of(area)
        when {
            // The firmware shows the pen's strokes. If the pen went off before a stroke was handled,
            // the page was posted without it: shown like any other change.
            reporting == Change.DRAWN_BY_PEN && enabled -> {
                firmwareInk = firmwareInk with stale
                return
            }

            reporting == Change.CAN_WAIT && enabled -> pageLate = pageLate with stale
            else -> markPage(stale)
        }
        requestPass(if (reporting == Change.CAN_WAIT) "page changed, can wait" else "page changed")
    }

    /** Another page has taken the place of the one shown: the ink that the firmware has drawn there goes. */
    fun pageReplaced() {
        checkThread()
        replaced = true
        markNew(null)
        markPage(Stale.Whole)
        requestPass("another page")
    }

    /** Black things have moved all over the page: the ghosts they left fade out. */
    fun fadeGhosts() {
        checkThread()
        fadeStep = 0
        requestPass("ghosts")
    }

    /** Runs [draw], which puts a stroke the pen made into the page: the firmware shows it already. */
    fun drawnByPen(draw: () -> Unit) = report(Change.DRAWN_BY_PEN, draw)

    /** Runs [draw], which changes the page in a way nobody waits for. */
    fun canWait(draw: () -> Unit) = report(Change.CAN_WAIT, draw)

    private fun report(change: Change, draw: () -> Unit) {
        checkThread()
        reporting = change
        try {
            draw()
        } finally {
            reporting = Change.TO_SHOW
        }
    }

    /**
     * The pen's own track over [area] has done its work: an eraser's, a lasso's, that of a stroke
     * dropped. The page doesn't have it, so showing the page there clears it. With the pen off it is
     * gone already. [faint]: only light dots, not as dark as ink.
     */
    fun clearTrack(area: ScreenArea, faint: Boolean = false) {
        checkThread()
        if (!enabled) return
        markPage(Stale.Part(area))
        if (!faint) darkTrack = true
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
        putOffFade()
        triggers += trigger
        if (passRequested) return
        passRequested = true
        val _ = timer.schedule(0) { pass() } // nothing cancels it
    }

    /**
     * Brings the surface and the pen to what the events noted, in this order: opens a session over a
     * new surface, ends the pen if it must, shows what the surface still lacks, turns the pen back on
     * if allowed. Then sets a timer for the next deadline (a pause ending, a retry).
     */
    private fun pass() {
        passRequested = false
        cancelWake?.invoke()
        cancelWake = null
        failedThisPass = false
        var wake: Long? = null
        val wanted = penSetup()
        if (newSurface) startSession(wanted.area)
        if (sessionOpen) {
            if (enabled && mustEndPen(wanted)) endPen()
            if (enabled) showUnderPen(wanted)
            if (!enabled) writeContent()
            // The page is on the panel, or recovery gave up on it (the pen should not stay off).
            val pageReadyOrRetriesExhausted =
                pageStale == null && finishFrom == null || failures > RECOVERY_ATTEMPTS
            if (!enabled && penAllowed() && pageReadyOrRetriesExhausted) turnPenOn(wanted)
            fade()
            wake = scheduleWake()
        }
        if (steps.isNotEmpty()) log("${triggers.joinToString()}: ${steps.joinToString("; ")} -> ${state(wake)}")
        triggers.clear()
        steps.clear()
    }

    /** The pen, on now, is not wanted, works on the wrong area, or writes on a page not shown yet. */
    private fun mustEndPen(wanted: PenSetup) =
        !penAllowed() || wanted.area != setup?.area || pageStale == Stale.Whole

    /** The pen may draw now: wanted, the page owns the surface, nothing is settling. */
    private fun penAllowed() =
        preview == null && timer.nowMillis >= penOffUntil && drawingWanted()

    /** Exits raw drawing, after a forced post of what is to show if the pen has touched the screen. */
    private fun endPen() {
        // Under a preview the page is not written; the end of the preview shows all of it.
        if (touched && preview == null) {
            pen.setInputEnabled(false)
            if (replaced || dotted) {
                pageLate = null
                markPage(Stale.Whole)
                writePage(force = true)
            } else {
                val _ = push(rough = false) // if it fails, it is tried again with the pen off
            }
            holdPen()
        }
        turnPenOff()
    }

    /**
     * What has to happen with the pen on waits only for the end of a stroke: gives the pen the tool
     * [wanted], and shows what changed.
     */
    private fun showUnderPen(wanted: PenSetup) {
        if (down) return
        if (wanted != setup || colorTaken) setUpPen(wanted)
        val lateDue = (pageLate != null || uiLate) && timer.nowMillis >= restsFrom
        if (pageStale == null && !uiStale && !lateDue) return
        // A surface that takes no posts is retried with the pen off.
        if (!push(rough = (pageStale != null || dotted) && !darkTrack)) turnPenOff()
    }

    /**
     * Posts all that changed and the strokes only the firmware shows. If the pen has touched the
     * screen, the post is forced through; what changed around the page shows with it, and the screen
     * takes posts again until the next touch. After a [rough] one the same area is late: it follows
     * as it is. Returns whether it was posted.
     */
    private fun push(rough: Boolean): Boolean {
        pageLate?.let { markPage(it) }
        // Nothing known to show (the pen is down now): its track is somewhere on the page.
        val lacking = firmwareInk?.let { pageStale with it } ?: pageStale ?: Stale.Whole
        val pushed = write(lacking.area, null, force = touched, rough)
        steps += "page ${if (!pushed) "push FAILED" else if (touched) "forced through" else "posted"}" +
            "${if (rough) ", rough" else ""} ${lacking.area ?: "whole"}"
        pageStale = lacking.takeUnless { pushed }
        if (pushed) nothingHidden()
        if (pushed && rough) {
            pageLate = lacking
            restsFrom = timer.nowMillis + FINISH_MS
        }
        return pushed
    }

    /** Drops the firmware's layer, and what only that shows; the screen takes posts again. */
    private fun turnPenOff() {
        pageLate?.let { markPage(it) }
        if (enabled) steps += "pen off"
        pen.setDrawingEnabled(false)
        enabled = false
        down = false
        nothingHidden()
    }

    /** Whatever the pen kept off the panel is on it, or is to be shown like any other change. */
    private fun nothingHidden() {
        touched = false
        firmwareInk = null
        darkTrack = false
        uiStale = false
        pageLate = null
        uiLate = false
    }

    private fun turnPenOn(wanted: PenSetup) {
        pen.resetPenDefaults()
        setUpPen(wanted)
        pen.setInputEnabled(true)
        pen.setRenderEnabled(true)
        enabled = true
        steps += "pen on"
    }

    private fun setUpPen(wanted: PenSetup) {
        pen.configure(wanted)
        setup = wanted
        colorTaken = false
        steps += "pen set up"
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

    /**
     * Posts the stale page area. Another page, or this one without the dots, comes rough, and
     * [FINISH_MS] after its last change as it is.
     */
    private fun writePage(force: Boolean = false) {
        val finish = finishFrom?.let { timer.nowMillis >= it } == true
        if (finish) markPage(Stale.Whole)
        val stale = pageStale ?: return
        val rough = !fastRefresh() && (replaced || dotted || finishFrom != null && !finish)
        if (!write(stale.area, null, force, rough)) {
            steps += "page post FAILED ${stale.area ?: "whole"}"
            return
        }
        pageStale = null
        finishFrom = if (rough) timer.nowMillis + FINISH_MS else null
        holdPen()
        steps += "page posted${if (rough) ", rough" else ""} ${stale.area ?: "whole"}"
    }

    /** Something happens: ghosts fade on only once it is quiet again, and the dots there are go now. */
    private fun putOffFade() {
        fadeFrom = timer.nowMillis + FADE_QUIET_MS
        if (!dotted) return
        if (enabled) pageLate = Stale.Whole else markPage(Stale.Whole)
        restsFrom = timer.nowMillis
    }

    /** There are ghosts, and nothing else to show. */
    private fun canFade() = fadeStep != null && !down && preview == null && pageStale == null &&
        finishFrom == null && pageLate == null && !uiLate && !fastRefresh()

    /** The next step of fading ghosts out, if it is due. After the last one the dots go. */
    private fun fade() {
        val step = fadeStep?.takeIf { canFade() && timer.nowMillis >= fadeFrom } ?: return
        if (step == FADE_STEPS) {
            fadeStep = null
            return requestPass("ghosts faded out")
        }
        if (!write(null, null, force = touched, dots = step)) return markPage(Stale.Whole)
        nothingHidden()
        fadeStep = step + 1
        steps += "dots $step"
    }

    /** Keeps the pen off until what was just posted, or is about to be, is on the panel. */
    private fun holdPen() {
        penOffUntil = timer.nowMillis + PEN_PAUSE_MS
    }

    /** Opens a session over a new surface, which shows nothing yet: the page, or the preview, is to write. */
    private fun startSession(area: PenArea) {
        newSurface = false
        dropSession()
        pen.openSession(area)
        sessionOpen = true
        steps += "session opened"
    }

    private fun dropSession() {
        turnPenOff()
        pen.closeSession()
        sessionOpen = false
        preview?.shown = false
        failures = 0
        fadeStep = null
        dotted = false
        finishFrom = null
        markPage(Stale.Whole)
    }

    /** Every write goes through here: counts failures for the recovery wake, one per pass. */
    private fun write(
        area: ScreenArea?, preview: P?, force: Boolean, rough: Boolean = false, dots: Int? = null
    ): Boolean {
        val ok = postToSurface(area, preview, force, rough, dots)
        if (ok) {
            failures = 0
            replaced = false
            dotted = dots != null
            pictureSafeFrom = timer.nowMillis + PICTURE_SAFE_MS
            fadeFrom = max(fadeFrom, timer.nowMillis + FADE_STEP_MS)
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
     * Wakes for the end of a pause, to show what could wait, or to retry a failed write while recovery
     * lasts. Returns when ([MainTimer.nowMillis]); null: no wake.
     */
    private fun scheduleWake(): Long? {
        val now = timer.nowMillis
        val lacking = pageStale != null || preview?.shown == false
        val pauseEnd = penOffUntil.takeIf { it > now }
        val retryAt = (now + RECOVERY_MS).takeIf { lacking && failures in 1..RECOVERY_ATTEMPTS }
        val rested = restsFrom.takeIf { enabled && !down && (pageLate != null || uiLate) }
        val finish = finishFrom?.takeIf { it > now && preview == null }
        val fading = fadeFrom.takeIf { canFade() }
        val next = listOfNotNull(pauseEnd, retryAt, rested, finish, fading).minOrNull() ?: return null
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
        return "pen=${if (!enabled) "off" else if (touched) "drawing" else "on"}, wanted=${drawingWanted()}, " +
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

/** What a change of the page is to the controller. */
private enum class Change { TO_SHOW, CAN_WAIT, DRAWN_BY_PEN }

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
