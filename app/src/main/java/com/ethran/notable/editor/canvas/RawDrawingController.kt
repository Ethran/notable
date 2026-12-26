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
 * How long the pen stays off after a post, or after the UI changed while it was off, so that the tap
 * which closes a menu leaves no mark. A colour BOOX needs 430 to 650 ms to finish a picture: a stroke
 * that begins earlier can leave its greys a little too light.
 */
internal const val PEN_PAUSE_MS = 300L

/**
 * How long a picture is on its way to the panel. A touch of the pen in the first 120 ms after a post
 * loses it. What the UI changes is posted a frame later, so this is a little longer.
 */
internal const val PICTURE_SAFE_MS = 200L

/**
 * How long after its rough picture the page follows as it is. With 100 to 250 ms between them, the
 * ink that went away leaves no ghost (measured on a BOOX).
 */
internal const val FINISH_MS = 150L

/** A pen that has been off the screen for this long rests: nobody is in the middle of a word. */
internal const val PEN_REST_MS = 1_000L

/** An idle canvas retries a failed write this often, this many times in a row. */
private const val RECOVERY_MS = 500L
private const val RECOVERY_ATTEMPTS = 5

/**
 * Owns one canvas surface: what it shows (the page or a preview [P]) and whether the Onyx pen draws.
 *
 * Events only note what has changed. After the main-thread task they came in, one [pass] writes the
 * surface and switches the pen. So the order of the events in a task doesn't matter, and what changes
 * together is shown in one post. Only the end of a session doesn't wait for a pass.
 *
 * **The pen holds the screen.** From its first touch the panel shows nothing but its ink, until a post
 * is forced through or the pen goes off. Both take away the ink that only the firmware has drawn, so
 * that is always part of the post.
 *
 * **The pen stays on** when part of the page changes (an undo), when the toolbar does, and when it gets
 * another tool. Turned off and on again, it would miss the beginning of the next stroke. The change
 * shows as soon as the pen is lifted.
 *
 * **The pen goes off** when it is not wanted (a menu, a moving page), when it gets another area (the
 * toolbar opens), and when all of the page changes: nobody should write on a page that is not there
 * yet. It comes back [PEN_PAUSE_MS] after the last post, or as soon as it comes near the screen.
 *
 * **Late** is what nobody waits for: a sharper background, a message, a picture lost to a touch. It is
 * shown once the pen rests ([PEN_REST_MS]), or together with something else.
 *
 * **Rough first.** Ink that goes away in one normal picture leaves a ghost. So an undo, an erase and
 * another page are shown twice: at once in black and white, and [FINISH_MS] later as they are. If the
 * pen comes down in between, the second picture is late.
 *
 * **A failed write** keeps the pen off and is tried again. After [RECOVERY_ATTEMPTS] the pen comes back
 * all the same. A new surface, a new owner of the preview and its end start to count anew.
 *
 * @param drawingWanted whether the pen may draw now: the user wants to, and the page is ready for it.
 * @param penSetup how the pen should draw now, and where.
 * @param postToSurface draws an area (null: all) of a picture and posts it. Returns whether that worked.
 *   Forced: it reaches the panel even while the pen holds the screen.
 * @param keepOld remembers what an area of the page shows before it changes, for a rough picture.
 * @param markNew the panel has never shown what is in an area (null: all) of the page. A rough picture
 *   needs to know that too.
 * @param fastRefresh whether fast refresh is on. Every picture is rough then.
 */
@MainThread
class RawDrawingController<P : Any>(
    private val pen: PenDevice,
    private val drawingWanted: () -> Boolean,
    private val penSetup: () -> PenSetup,
    private val postToSurface: (area: ScreenArea?, picture: Picture<P>, force: Boolean) -> Boolean,
    private val keepOld: (area: ScreenArea) -> Unit,
    private val markNew: (area: ScreenArea?) -> Unit,
    private val timer: MainTimer,
    private val fastRefresh: () -> Boolean = { false },
    private val checkThread: () -> Unit = { checkMainThread("RawDrawingController") },
    private val log: (String) -> Unit = { rawDrawingLog.d(it) },
) {
    // --- The pen ---

    /** There is a new surface: a session is to open over it. */
    private var newSurface = false
    private var sessionOpen = false

    /** What the pen was last set up with. */
    private var setup: PenSetup? = null

    /** The firmware has erased, and goes on with its eraser until the pen is set up again. */
    private var hasEraser = false

    /** The pen draws: input and render are on, always together. */
    var enabled = false
        private set

    /** The pen has touched the screen since the last forced post, and holds it. */
    private var touched = false

    /** The pen is on the screen now. */
    private var down = false

    /** The pen stays off until then. */
    private var penOffUntil = 0L

    // --- What is to show ---

    /** A preview owns the surface (QuickNav). null: the page does. */
    private var preview: Preview<P>? = null

    /** Part of the page to show now. null: none. */
    private var pageStale: Stale? = null

    /** Part of the page to show from [lateFrom] on. null: none. */
    private var pageLate: Stale? = null
    private var lateFrom = 0L

    /** Whether the UI has changed while the pen held the screen, and needs a post to show. */
    private var uiDue = Due.NOT

    /** Where only the firmware has drawn since the last post: strokes and tracks. null: nowhere. */
    private var firmwareInk: Stale? = null

    /** A track of the pen has to go, which the page never had. null: none. */
    private var track: Track? = null

    /** Another page has taken the place of the one on the panel. */
    private var replaced = false
    private val ghosts = GhostFade()

    /** What the changes of the page reported now are. */
    private var reporting = Change.TO_SHOW

    // --- What is on its way ---

    /** A touch of the pen before that loses the last picture. */
    private var pictureSafeFrom = 0L

    /** The same for what the UI has changed. */
    private var uiSafeFrom = 0L

    /** Failed writes in a row, one per [pass] at most. */
    private var failures = 0

    /** The surface takes no posts at the moment: no more tries in this pass. */
    private var failedThisPass = false

    // --- The next pass ---

    private var cancelWake: (() -> Unit)? = null

    /** A pass follows after the current main-thread task. */
    private var passRequested = false

    // For the log: what asked for the pass, and what it did.
    private val triggers = linkedSetOf<String>()
    private val steps = mutableListOf<String>()

    private val now get() = timer.nowMillis

    // --- Events ---

    /** The surface was created or resized: all of it is to show, and then the pen comes on. */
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
     * The UI around the page has changed (a menu, the toolbar), and maybe [drawingWanted] with it.
     * [canWait]: nobody waits for it, such as a message.
     */
    fun uiChanged(canWait: Boolean = false) {
        checkThread()
        if (touched) {
            uiDue = maxOf(uiDue, if (canWait) Due.LATE else Due.NOW)
        } else {
            // Android shows it by itself, unless the pen touches the screen too soon.
            uiSafeFrom = now + PICTURE_SAFE_MS
            if (!enabled && !canWait) holdPen()
        }
        requestPass(if (canWait) "UI changed, can wait" else "UI changed")
    }

    /**
     * The pen comes near the page. If it is off, it comes on without waiting for the end of the pause,
     * so that a stroke keeps its beginning. It only waits for a page on its way to the panel: it would
     * lose that, and write on the page before.
     */
    fun penNear() {
        checkThread()
        ghosts.putOff(now)
        val soonest = max(now, pictureSafeFrom)
        if (soonest >= penOffUntil && !ghosts.dotted) return
        penOffUntil = min(penOffUntil, soonest)
        requestPass("pen near")
    }

    /** The pen went down on the page, to draw or, [erasing], with its side button or its other end. */
    fun penTouched(erasing: Boolean = false) {
        checkThread()
        // Reported late: the pen has gone off since, and all is shown.
        if (!enabled) return
        touched = true
        down = true
        if (erasing) {
            // The firmware draws the eraser's track in the colour of the pen.
            pen.setTrackColor(ERASER_TRACK_COLOR)
            hasEraser = true
        }
        // What was still on its way is lost.
        if (now < pictureSafeFrom) pageLate = Stale.Whole
        if (now < uiSafeFrom) uiDue = maxOf(uiDue, Due.LATE)
        putOffFade()
    }

    /**
     * The pen left the screen, and what it did is in the page. It may have become an eraser in the
     * middle of its stroke, with only the end reported as [erasing].
     */
    fun penLifted(erasing: Boolean = false) {
        checkThread()
        down = false
        if (erasing) hasEraser = true
        if (enabled) lateFrom = now + PEN_REST_MS
        requestPass("pen lifted")
    }

    /** [area] of the page is about to change. */
    fun pageChanging(area: ScreenArea) {
        checkThread()
        if (!enabled) return
        if (reporting == Change.DRAWN_BY_PEN) markNew(area) else keepOld(area)
    }

    /** [area] of the page (null: all of it) has changed. */
    fun pageChanged(area: ScreenArea?) {
        checkThread()
        val changed = Stale.of(area)
        when {
            // With the pen off, a stroke that is handled late is a change like any other.
            !enabled || reporting == Change.TO_SHOW -> pageStale = pageStale with changed

            reporting == Change.CAN_WAIT -> pageLate = pageLate with changed

            // On the screen already.
            reporting == Change.DRAWN_BY_PEN -> {
                firmwareInk = firmwareInk with changed
                return
            }
        }
        requestPass(if (reporting == Change.CAN_WAIT) "page changed, can wait" else "page changed")
    }

    /** Another page has taken the place of the one shown. */
    fun pageReplaced() {
        checkThread()
        replaced = true
        markNew(null)
        pageStale = Stale.Whole
        requestPass("another page")
    }

    /** The page has moved, and has left ghosts of everything black: they fade out. */
    fun fadeGhosts() {
        checkThread()
        ghosts.start()
        requestPass("ghosts")
    }

    /** Runs [draw], which puts a stroke of the pen into the page. */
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
     * The track that the pen has left over [area] has done its work: that of an eraser, of a lasso, or
     * of a stroke that is dropped. It goes when the page is shown there, which doesn't have it. With
     * the pen off it is gone already. [faint]: made of light dots, not as dark as ink.
     */
    fun clearTrack(area: ScreenArea, faint: Boolean = false) {
        checkThread()
        if (!enabled) return
        firmwareInk = firmwareInk with Stale.Part(area)
        if (track != Track.DARK) track = if (faint) Track.FAINT else Track.DARK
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
        pageStale = Stale.Whole
        requestPass("end preview")
        return true
    }

    // --- The pass: every write, and every switch of the pen ---

    /** Asks for a [pass] after the current main-thread task. */
    private fun requestPass(trigger: String) {
        putOffFade()
        triggers += trigger
        if (passRequested) return
        passRequested = true
        val _ = timer.schedule(0) { pass() } // nothing cancels it
    }

    /** Brings the surface and the pen to what the events have noted, and sets a timer for the next pass. */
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
            if (!enabled) writeSurface()
            if (!enabled && canStartPen()) turnPenOn(wanted)
            fadeStep()
            wake = scheduleWake()
        }
        if (steps.isNotEmpty()) log("${triggers.joinToString()}: ${steps.joinToString("; ")} -> ${state(wake)}")
        triggers.clear()
        steps.clear()
    }

    /** The pen, on now, is not wanted, has another area, or would write on a page not shown yet. */
    private fun mustEndPen(wanted: PenSetup) =
        !penAllowed() || wanted.area != setup?.area || pageStale == Stale.Whole

    /** The page is there to write on, or the surface has given no hope of showing it. */
    private fun canStartPen() = penAllowed() && (pageShown() || failures > RECOVERY_ATTEMPTS)

    private fun penAllowed() = preview == null && now >= penOffUntil && drawingWanted()

    /** All of the page is on the panel as it is. */
    private fun pageShown() = pageStale == null && pageLate == null

    /** All that the panel shows of the page has to go: another page, or the dots of [ghosts]. */
    private fun allGoes() = (replaced || ghosts.dotted) && !fastRefresh()

    /** With the pen on, there is something to post now. */
    private fun somethingDue() =
        pageStale != null || track != null || uiDue == Due.NOW || somethingLate() && now >= lateFrom

    private fun somethingLate() = pageLate != null || uiDue == Due.LATE || touched && ghosts.active

    /** Shows what is to show, through the ink if the pen holds the screen, and turns the pen off. */
    private fun endPen() {
        // Without the pen, nothing has to wait for it.
        lateFrom = now
        // Under a preview the page is not written. The end of the preview shows all of it.
        if (touched && preview == null) {
            pen.setInputEnabled(false)
            val _ = postPage(rough = allGoes()) // if it fails, it is tried again with the pen off
            holdPen()
        }
        turnPenOff()
    }

    /** With the pen on, all that is to happen waits only for the end of a stroke. */
    private fun showUnderPen(wanted: PenSetup) {
        if (down) return
        if (wanted != setup || hasEraser) setUpPen(wanted)
        if (!somethingDue()) return
        // A dark track would stay in a rough picture, wherever the page is grey or coloured.
        val rough = (allGoes() || pageStale != null) && track != Track.DARK
        // A surface that takes no posts is retried with the pen off.
        if (!postPage(rough)) turnPenOff()
    }

    /** With the pen off: writes what the surface lacks. */
    private fun writeSurface() {
        if (failedThisPass) return
        val shown = preview
        if (shown != null) {
            if (!shown.shown) shown.shown = write(null, Picture.Preview(shown.bitmap), force = false)
            return
        }
        val stillRough = pageLate != null && now < lateFrom
        if (pageStale == null && (pageLate == null || stillRough)) return
        if (postPage(rough = allGoes() || stillRough && !fastRefresh())) holdPen()
    }

    /**
     * Posts all that the panel lacks of the page. After a [rough] post, the same area is late: it
     * follows as it is. Returns whether it was posted.
     */
    private fun postPage(rough: Boolean): Boolean {
        // If nothing is known to be lacking, the pen is down, and its track is somewhere on the page.
        val lacking = pageStale with pageLate with firmwareInk ?: Stale.Whole
        if (!write(lacking.area, if (rough) Picture.RoughPage else Picture.Page, force = touched)) {
            pageStale = lacking
            pageLate = null
            return false
        }
        pageStale = null
        pageLate = lacking.takeIf { rough }
        if (rough) lateFrom = now + FINISH_MS
        nothingHidden()
        return true
    }

    /** Drops the firmware's layer. The panel takes pictures again. */
    private fun turnPenOff() {
        if (enabled) steps += "pen off"
        pen.setDrawingEnabled(false)
        enabled = false
        down = false
        nothingHidden()
    }

    /** The pen no longer keeps anything off the panel. */
    private fun nothingHidden() {
        touched = false
        firmwareInk = null
        uiDue = Due.NOT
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
        hasEraser = false
        steps += "pen set up"
    }

    /** Keeps the pen off until what was just posted, or is about to be, is on the panel. */
    private fun holdPen() {
        penOffUntil = now + PEN_PAUSE_MS
    }

    /** Something has happened: ghosts fade on only once it is quiet again, and dots on the page go now. */
    private fun putOffFade() {
        ghosts.putOff(now)
        if (!ghosts.dotted) return
        pageLate = Stale.Whole
        lateFrom = now
    }

    private fun canFade() = ghosts.active && !touched && preview == null && pageShown() && !fastRefresh()

    /** Shows the next step of [ghosts], if it is time and nothing else is to show. */
    private fun fadeStep() {
        if (!canFade() || now < ghosts.nextFrom) return
        val step = ghosts.step
        if (step == null) requestPass("ghosts have faded")
        else if (!write(null, Picture.DottedPage(step), force = false)) pageStale = Stale.Whole
    }

    /** Opens a session over a new surface, which shows nothing yet. */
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
        ghosts.stop()
        pageStale = Stale.Whole
        pageLate = null
    }

    /** Every write goes through here. */
    private fun write(area: ScreenArea?, picture: Picture<P>, force: Boolean): Boolean {
        val posted = postToSurface(area, picture, force)
        steps += "$picture ${area ?: "whole"} ${if (!posted) "FAILED" else if (force) "forced through" else "posted"}"
        if (posted) {
            failures = 0
            replaced = false
            track = null
            ghosts.posted(picture, now)
            pictureSafeFrom = now + PICTURE_SAFE_MS
        } else if (!failedThisPass) {
            failures++
            failedThisPass = true
        }
        return posted
    }

    /**
     * Sets a timer for the next thing to do by itself: the pen comes back, something late is shown, a
     * failed write is retried, or ghosts fade on. Returns when ([MainTimer.nowMillis]); null: nothing.
     */
    private fun scheduleWake(): Long? {
        val now = now
        val lacking = pageStale != null || preview?.shown == false
        val next = listOfNotNull(
            penOffUntil.takeIf { it > now },
            lateFrom.takeIf { somethingLate() && !down && preview == null },
            (now + RECOVERY_MS).takeIf { lacking && failures in 1..RECOVERY_ATTEMPTS },
            ghosts.nextFrom.takeIf { canFade() },
        ).minOrNull() ?: return null
        cancelWake = timer.schedule(next - now) {
            cancelWake = null
            triggers += "timer"
            pass()
        }
        return next
    }

    /** For the log: the pen's state, why it is off (not wanted, a pause, a preview), the [wake]. */
    private fun state(wake: Long?): String {
        val surface = when (preview?.shown) {
            null -> "page"
            true -> "preview"
            false -> "preview pending"
        }
        return "pen=${if (!enabled) "off" else if (touched) "drawing" else "on"}, wanted=${drawingWanted()}, " +
            "pause=${max(0L, penOffUntil - now)} ms, open=$sessionOpen, surface=$surface, " +
            "page stale=${pageStale ?: "none"}, late=${pageLate ?: "none"}, failures=$failures, " +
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

/** When something has to show. In order: the later one counts more. */
private enum class Due { NOT, LATE, NOW }

/** What the pen's track looks like: light dots, or as dark as ink. */
private enum class Track { FAINT, DARK }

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
private infix fun Stale?.with(other: Stale?): Stale? = when {
    this == null -> other
    other == null -> this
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
