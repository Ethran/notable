package com.ethran.notable.editor.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The pauses the harness gives the controller: after a post, and after a quick change. */
private const val PAUSE = 300L
private const val QUICK_PAUSE = 150L

/**
 * The controller's rules, checked at every write and every SDK call against fakes of the panel
 * and the SDK. A random test drives the same events production sends (pen intent, page changes,
 * erases, previews and their ends, surface teardown, failed writes, late callbacks) in any order,
 * alone or several in one main-thread task; the scenario tests pin the sequences reviews and device
 * tests asked about.
 */
class RawDrawingControllerTest {

    /**
     * Behaves like TouchHelper in onyxsdk-pen 1.5.9 (see [PenDevice]), and fails on the call orders
     * that misbehave on a panel: input on before the pen is configured, the render on without
     * input (a frozen screen), the pen defaults reset with input on.
     */
    private class FakePenDevice : PenDevice {
        var created = false
        var render = false
        var input = false

        /** The pen style was set after the last [resetPenDefaults]. */
        var armed = false

        /** Called before input changes, with the new value. */
        var beforeInputChange: (Boolean) -> Unit = {}

        override fun setDrawingEnabled(enabled: Boolean) {
            setRenderEnabled(enabled)
            setInputEnabled(enabled)
            resetPenDefaults()
        }

        override fun setRenderEnabled(enabled: Boolean) {
            if (!created || render == enabled) return
            if (enabled) assertTrue("render on without input (frozen screen)", input)
            render = enabled
        }

        override fun setInputEnabled(enabled: Boolean) {
            if (!created || input == enabled) return
            if (enabled) assertTrue("input on before the pen is configured", armed)
            beforeInputChange(enabled)
            input = enabled
        }

        override fun resetPenDefaults() {
            assertFalse("pen defaults reset with input on", input && created)
            armed = false
        }

        override fun openSession() {
            render = false
            input = false
            created = true
        }

        override fun closeSession() {
            created = false
            render = false
            input = false
        }
    }

    /** Virtual time; tasks run in time order, then in the order they were scheduled. */
    private class FakeTimer : MainTimer {
        private class Task(val at: Long, val seq: Long, val action: () -> Unit) {
            var cancelled = false
        }

        var now = 0L
            private set
        override val nowMillis get() = now
        private var seq = 0L
        private val tasks = mutableListOf<Task>()

        override fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit {
            val task = Task(now + delayMillis, seq++, action)
            tasks += task
            return { task.cancelled = true }
        }

        fun advanceBy(millis: Long) = runUntil(now + millis)

        fun advanceUntilIdle() = runUntil(Long.MAX_VALUE)

        /** Runs what is due now, as the main thread does after a task. */
        fun runDue() = runUntil(now)

        private fun runUntil(time: Long) {
            while (true) {
                val next = tasks.filter { !it.cancelled && it.at <= time }
                    .minWithOrNull(compareBy({ it.at }, { it.seq })) ?: break
                tasks.remove(next)
                now = maxOf(now, next.at)
                next.action()
            }
            tasks.removeAll { it.cancelled }
            if (time != Long.MAX_VALUE) now = maxOf(now, time)
        }
    }

    /** One write to the surface, with the pen state at that moment. */
    private data class Write(
        val at: Long,
        val area: ScreenArea?,
        val preview: String?,
        val force: Boolean,
        val ok: Boolean,
        val input: Boolean,
        val render: Boolean,
    ) {
        val wholePage get() = preview == null && area == null
    }

    private class Harness {
        val timer = FakeTimer()
        val device = FakePenDevice()
        var wanted = true

        /** Whether the surface takes posts. */
        var surfaceValid = true

        /** The preview QuickNav shows; null: the page owns the surface. */
        var preview: String? = null
        val writes = mutableListOf<Write>()

        /** Page changes not yet known to be on the panel (null: the whole page). */
        val pending = mutableListOf<ScreenArea?>()

        /** A page post that ended the pen is on its way to the panel until then. */
        private var postSettles = 0L

        val controller = RawDrawingController<String>(
            pen = device,
            drawingWanted = { wanted },
            configurePen = { device.armed = true },
            postToSurface = { area, preview, force ->
                writes += Write(timer.now, area, preview, force, surfaceValid, device.input, device.render)
                assertTrue("write without a session", device.created)
                if (preview == null) {
                    assertEquals("page written over a preview", null, this.preview)
                } else {
                    assertEquals("a preview not asked for", this.preview, preview)
                }
                if (!force) assertFalse("plain post under the firmware render", device.render)
                if (force) assertFalse("forced push with input on", device.input)
                if (force) postSettles = timer.now + if (quick) QUICK_PAUSE else PAUSE
                if (surfaceValid && preview == null) pending.removeAll { covers(area, it) }
                surfaceValid
            },
            timer = timer,
            pauseMillis = { if (it) QUICK_PAUSE else PAUSE },
            checkThread = {},
            log = {},
        )

        init {
            device.beforeInputChange = { on ->
                if (on) assertTrue("pen back while a post settles", timer.now >= postSettles)
            }
        }

        /** A quick change is waiting for its post. */
        private var quick = false
        private var taskDepth = 0

        /** Runs [events] as one main-thread task; then what is due runs, such as the pass they asked for. */
        fun task(events: () -> Unit) {
            taskDepth++
            events()
            if (--taskDepth > 0) return
            timer.runDue()
            quick = false
        }

        // The events production sends, each noting the page change it makes. Each is a task of its
        // own, unless it is called in [task].

        fun rebuildSession() = task {
            pending += null
            controller.rebuildSession()
        }

        fun closeSession() = task { controller.closeSession() }

        fun drawingConditionsChanged() = task {
            pending += null
            controller.drawingConditionsChanged()
        }

        /** A pan or zoom moves the page. */
        var moving = false
            private set

        fun pageMoving(moving: Boolean) = task {
            this.moving = moving
            controller.pageMoving(moving)
        }

        fun pageChanged(area: ScreenArea?) = task {
            pending += area
            controller.pageChanged(area)
        }

        /** An erase, a lasso or a dropped stroke; without the pen its track is gone already. */
        fun clearTrack(area: ScreenArea, quick: Boolean = false) = task {
            if (controller.enabled) {
                pending += area
                if (quick) this.quick = true
            }
            controller.clearTrack(area, quick)
        }

        /** A stroke handled; the firmware shows it if the pen is still on, else the app does. */
        fun strokeDrawn(area: ScreenArea) = task {
            if (!controller.enabled) pending += area
            controller.drawnByPen { controller.pageChanged(area) }
        }

        /** The QuickNav scrub under way (or the last one). */
        var scrub = 1

        /** Who showed [preview]. */
        var previewOwner: Int? = null

        fun showPreview(token: String, scrub: Int = this.scrub) = task {
            preview = token
            previewOwner = scrub
            controller.showPreview(scrub, "page-$token", token)
        }

        /** [scrub] ended; its preview, or an earlier scrub's, ends if it still owns the surface. */
        fun endPreview(scrub: Int = this.scrub) = task {
            val owner = previewOwner
            val ends = preview != null && owner != null && owner <= scrub
            if (ends) {
                preview = null
                previewOwner = null
                pending += null
            }
            assertEquals("ends its own preview only", ends, controller.endPreview(scrub))
        }

        fun pageWrites() = writes.filter { it.preview == null }

        /** Holds after every event. */
        fun assertInvariants(step: String) {
            assertEquals("$step: input and render together", device.input, device.render)
            assertEquals("$step: record matches the device", device.input, controller.enabled)
            assertTrue("$step: enabled without the pen style", !device.input || device.armed)
            if (preview != null) assertFalse("$step: pen on over a preview", device.input)
            if (moving) assertFalse("$step: pen on while the page moves", device.input)
        }

        fun assertConverged(step: String) {
            val expected = device.created && wanted && preview == null
            assertEquals("$step: pen converges", expected, device.input)
            assertTrue("$step: page changes never shown: $pending", pending.isEmpty() || !device.created)
        }

        private fun covers(written: ScreenArea?, change: ScreenArea?) = when {
            written == null -> true
            change == null -> false
            else -> written.left <= change.left && written.top <= change.top &&
                written.right >= change.right && written.bottom >= change.bottom
        }
    }

    private fun area(random: Random): ScreenArea {
        val x = random.nextInt(0, 90)
        val y = random.nextInt(0, 90)
        return ScreenArea(x, y, x + random.nextInt(1, 10), y + random.nextInt(1, 10))
    }

    private val box = ScreenArea(10, 10, 20, 20)
    private val otherBox = ScreenArea(50, 50, 60, 60)

    @Test
    fun randomSchedulesKeepTheRulesAndShowEveryChange() {
        repeat(1000) { seed ->
            val random = Random(seed)
            val h = Harness()
            h.rebuildSession()
            // The collector reports a change one dispatch later; other work can run in between.
            var conditionsChangePending = false
            val trace = mutableListOf<String>()
            fun event(id: Int): String = when (random.nextInt(24)) {
                in 0..5 -> {
                    h.wanted = !h.wanted
                    conditionsChangePending = true
                    "wanted=${h.wanted}"
                }
                in 6..9 -> {
                    val a = if (random.nextInt(3) == 0) null else area(random)
                    h.pageChanged(a)
                    "pageChanged($a)"
                }
                in 10..12 -> {
                    val a = area(random)
                    val quick = random.nextBoolean()
                    h.clearTrack(a, quick)
                    "clearTrack($a, $quick)"
                }
                13, 14 -> { h.rebuildSession(); "rebuildSession" }
                15 -> { h.closeSession(); "closeSession" }
                16 -> {
                    h.surfaceValid = !h.surfaceValid
                    "surfaceValid=${h.surfaceValid}"
                }
                17, 18 -> {
                    // A new scrub, often before the end of the last one is handled.
                    h.scrub++
                    val token = "preview$id"
                    h.showPreview(token)
                    "showPreview(${h.scrub}, $token)"
                }
                19 -> { h.endPreview(); "endPreview(${h.scrub})" }
                20 -> { h.endPreview(h.scrub - 1); "late endPreview(${h.scrub - 1})" }
                21 -> {
                    // A pan or zoom starts, or settles (each event is ordered, sent once).
                    h.pageMoving(!h.moving)
                    "pageMoving(${h.moving})"
                }
                else -> {
                    // Also a late one, handled after the pen went off.
                    val a = area(random)
                    h.strokeDrawn(a)
                    "strokeDrawn($a)"
                }
            }
            repeat(60) { step ->
                if (random.nextInt(3) == 0) {
                    val ms = random.nextLong(0, 800)
                    h.timer.advanceBy(ms)
                    trace += "advance($ms)"
                } else h.task {
                    val events = List(if (random.nextInt(3) == 0) 3 else 1) { event(step * 3 + it) }
                    trace += events.joinToString("+")
                    if (conditionsChangePending && random.nextInt(3) != 0) {
                        h.drawingConditionsChanged()
                        conditionsChangePending = false
                    }
                }
                h.assertInvariants("seed $seed, after ${trace.joinToString()}")
            }
            // Scrubbing ends (whichever way), the surface works and is there, the collector catches up.
            h.previewOwner?.let { h.endPreview(it) }
            if (h.moving) h.pageMoving(false)
            h.surfaceValid = true
            if (!h.device.created) h.rebuildSession()
            if (conditionsChangePending) h.drawingConditionsChanged()
            h.pageChanged(ScreenArea(0, 0, 1, 1)) // any later event writes what failed before
            h.timer.advanceUntilIdle()
            val step = "seed $seed, at the end of ${trace.joinToString()}"
            h.assertInvariants(step)
            h.assertConverged(step)
        }
    }

    // --- Pen on and off ---

    @Test
    fun openingASessionShowsThePageThenTurnsThePenOn() {
        val h = Harness()
        h.rebuildSession()
        assertTrue(h.writes.single().wholePage)
        assertTrue(h.device.input)
        assertTrue(h.device.render)
    }

    @Test
    fun rebuildingTheSessionWhileDrawingKeepsThePenOn() {
        val h = Harness()
        h.rebuildSession()
        h.rebuildSession() // toolbar toggled
        assertTrue(h.device.input)
        h.assertConverged("after a rebuild")
    }

    @Test
    fun turningThePenOffShowsThePageBeforeTheFirmwareLayerIsDropped() {
        val h = Harness()
        h.rebuildSession()
        val before = h.writes.size
        h.wanted = false
        h.drawingConditionsChanged()
        val w = h.writes.drop(before).single()
        assertTrue("the whole page", w.wholePage)
        assertTrue("forced through while the firmware still shows its layer", w.force && w.render)
        assertFalse("without taking more input", w.input)
        assertFalse(h.device.input)
    }

    @Test
    fun closingAPopupBringsThePenBackAtOnce() {
        val h = Harness()
        h.rebuildSession()
        h.wanted = false // a popup opens
        h.drawingConditionsChanged()
        h.timer.advanceBy(1_000)
        h.wanted = true // and closes
        h.drawingConditionsChanged()
        assertTrue("the page is shown first", h.writes.last().wholePage)
        assertTrue("and the pen is back with no wait", h.device.input)
    }

    /** The pen is off while a pan or zoom moves the page; the last step reaches the panel before it comes back. */
    @Test
    fun theEndOfAMovePostsNothingAndThePenComesBackWhenThePageHasSettled() {
        val h = Harness()
        h.rebuildSession()
        h.pageMoving(true)
        assertFalse("off while the page moves", h.device.input)
        h.timer.advanceBy(1_000)
        h.pageChanged(null) // the last step of the gesture
        assertFalse(h.device.input)
        val writes = h.writes.size
        h.pageMoving(false)
        h.timer.advanceBy(PAUSE - 1)
        assertFalse("off while the post settles", h.device.input)
        h.timer.advanceBy(1)
        assertTrue(h.device.input)
        assertEquals("the page is on the panel already", writes, h.writes.size)
    }

    @Test
    fun aPageMovedUnderAPopupDoesNotDelayThePopupsClose() {
        val h = Harness()
        h.rebuildSession()
        h.pageMoving(true)
        h.wanted = false // a popup opens
        h.drawingConditionsChanged()
        h.pageMoving(false)
        h.timer.advanceBy(1_000)
        h.wanted = true // and closes
        h.drawingConditionsChanged()
        assertTrue(h.device.input)
    }

    @Test
    fun thePenIsConfiguredBeforeItsInputComesOn() {
        val h = Harness()
        // The fake fails if input comes on unarmed or the pen is reset with input on.
        h.rebuildSession()
        h.wanted = false
        h.drawingConditionsChanged()
        h.wanted = true
        h.drawingConditionsChanged()
        h.timer.advanceUntilIdle()
        assertTrue(h.device.input)
        assertTrue(h.device.armed)
    }

    // --- Page changes while the pen draws ---

    @Test
    fun aPageChangeTurnsThePenOffUntilThePostHasSettled() {
        val h = Harness()
        h.rebuildSession()
        h.pageChanged(box) // an undo, the line tool, a selection
        val w = h.writes.last()
        assertEquals("only what changed", box, w.area)
        assertTrue(w.force)
        assertFalse(h.device.input)
        h.timer.advanceBy(PAUSE - 1)
        assertFalse("off while the post settles", h.device.input)
        h.timer.advanceBy(1)
        assertTrue(h.device.input)
    }

    @Test
    fun pageChangesDuringTheHoldExtendIt() {
        val h = Harness()
        h.rebuildSession()
        h.pageChanged(null) // a scroll starts
        h.timer.advanceBy(200)
        h.pageChanged(null) // and goes on
        h.timer.advanceBy(PAUSE - 1)
        assertFalse(h.device.input)
        h.timer.advanceBy(1)
        assertTrue(h.device.input)
    }

    @Test
    fun theEndOfAHoldFollowsTheLatestIntent() {
        val h = Harness()
        h.rebuildSession()
        h.pageChanged(null) // the pen is held off
        h.wanted = false // a popup opened; its collector has not reported it yet
        h.timer.advanceUntilIdle()
        assertFalse("not back over the popup", h.device.input)
        h.drawingConditionsChanged()
        h.wanted = true
        h.drawingConditionsChanged()
        h.assertConverged("after the popup closed")
    }

    @Test
    fun aWriteThatFailsOnceIsRecoveredOnAnIdleCanvas() {
        val h = Harness()
        h.rebuildSession()
        h.surfaceValid = false
        h.pageChanged(box)
        h.timer.advanceBy(PAUSE) // the hold ends; the write fails again
        assertFalse("the pen waits for the page", h.device.input)
        h.surfaceValid = true
        h.timer.advanceBy(500) // no editor event: the recovery wake
        assertTrue(h.pageWrites().last().let { it.ok && it.area == box })
        h.timer.advanceUntilIdle()
        h.assertConverged("after the recovery")
    }

    @Test
    fun aFailedPostIsWrittenByTheNextEvent() {
        val h = Harness()
        h.rebuildSession()
        h.surfaceValid = false
        h.pageChanged(box)
        h.surfaceValid = true
        h.pageChanged(otherBox) // before the recovery wake
        assertTrue(h.pageWrites().last().let { it.ok && it.area == box.union(otherBox) })
        h.timer.advanceUntilIdle()
        h.assertConverged("after the next event")
    }

    @Test
    fun aPostAfterAFailedOneSettlesBeforeThePenComesBack() {
        val h = Harness()
        h.rebuildSession()
        h.surfaceValid = false
        h.pageChanged(box) // the pen goes off; the post fails
        h.surfaceValid = true
        h.timer.advanceBy(PAUSE) // the hold ends; the retry succeeds
        assertTrue(h.pageWrites().last().let { it.ok && it.at == PAUSE })
        assertFalse("not back on the tick of the post", h.device.input)
        h.timer.advanceBy(PAUSE - 1)
        assertFalse("off while that post settles", h.device.input)
        h.timer.advanceBy(1)
        assertTrue(h.device.input)
    }

    @Test
    fun aQuickChangeBringsThePenBackSooner() {
        val h = Harness()
        h.rebuildSession()
        h.clearTrack(box, quick = true) // a stroke erased
        assertEquals(box, h.writes.last().area)
        h.timer.advanceBy(QUICK_PAUSE - 1)
        assertFalse(h.device.input)
        h.timer.advanceBy(1)
        assertTrue(h.device.input)
    }

    @Test
    fun aPostAfterAFailedQuickOneSettlesBeforeThePenComesBack() {
        val h = Harness()
        h.rebuildSession()
        h.surfaceValid = false
        h.clearTrack(box, quick = true) // the forced push fails
        h.surfaceValid = true
        h.timer.advanceBy(QUICK_PAUSE) // the pause ends; the plain post succeeds
        assertTrue(h.pageWrites().last().let { it.ok && it.area == box && it.at == QUICK_PAUSE })
        assertFalse("not back on the tick of the post", h.device.input)
        h.timer.advanceBy(PAUSE - 1)
        assertFalse("off while that post settles", h.device.input)
        h.timer.advanceBy(1)
        assertTrue(h.device.input)
    }

    @Test
    fun aFailedPushIsWrittenByTheNextEventWhileThePenStaysOff() {
        val h = Harness()
        h.rebuildSession()
        h.surfaceValid = false
        h.pageChanged(box)
        h.surfaceValid = true
        h.wanted = false // a popup opens during the pause
        h.drawingConditionsChanged()
        h.timer.advanceUntilIdle()
        assertTrue("shown with the pen off", h.pending.isEmpty())
        assertFalse(h.device.input)
    }

    /** An erased stroke and the eraser's track, a selection and the lasso's: one post, one pause. */
    @Test
    fun changesOfOneTaskAreShownInOnePost() {
        val h = Harness()
        h.rebuildSession()
        val writes = h.writes.size
        h.task {
            h.pageChanged(box)
            h.clearTrack(otherBox)
        }
        assertEquals(box.union(otherBox), h.writes.drop(writes).single().area)
    }

    // --- Strokes only the firmware shows ---

    @Test
    fun theEndOfThePenAlsoPostsTheStrokesOnlyTheFirmwareShows() {
        val h = Harness()
        h.rebuildSession()
        h.strokeDrawn(otherBox)
        h.pageChanged(box)
        assertEquals(box.union(otherBox), h.writes.last().area)
    }

    @Test
    fun theEndOfThePenForgetsTheFirmwaresStrokes() {
        val h = Harness()
        h.rebuildSession()
        h.strokeDrawn(otherBox)
        h.pageChanged(null) // the pen goes off: the page is posted with the stroke, the layer dropped
        h.timer.advanceUntilIdle()
        h.pageChanged(box)
        assertEquals("only what changed", box, h.writes.last().area)
    }

    @Test
    fun aStrokeHandledAfterThePenWentOffIsPostedByTheApp() {
        val h = Harness()
        h.rebuildSession()
        h.wanted = false // a popup opened right after the stroke, before its points were handled
        h.drawingConditionsChanged()
        h.strokeDrawn(box)
        assertEquals(box, h.writes.last().area)
        assertTrue(h.pending.isEmpty())
    }

    // --- QuickNav previews ---

    @Test
    fun nothingWritesThePageWhileAPreviewOwnsTheSurface() {
        val h = Harness()
        h.rebuildSession()
        h.showPreview("p1")
        assertFalse("pen off for the preview", h.device.input)
        val writes = h.writes.size
        h.pageChanged(box) // a late erase
        h.pageChanged(null) // a background redraw
        h.surfaceValid = false
        h.timer.advanceUntilIdle()
        h.surfaceValid = true
        assertEquals("no page write over the preview", writes, h.writes.size)
        h.endPreview()
        h.timer.advanceUntilIdle()
        assertTrue("the end of the preview shows every change", h.pending.isEmpty())
        h.assertConverged("after the preview")
    }

    @Test
    fun scrubbingToAnotherPageShowsThatPageWhenTheScrubEnds() {
        val h = Harness()
        h.rebuildSession()
        h.showPreview("p1")
        h.pageChanged(null) // the chosen page is switched in and redrawn before the scrub's end lands
        assertEquals("withheld while the preview owns the surface", "p1", h.writes.last().preview)
        h.endPreview()
        assertTrue(h.pageWrites().last().let { it.ok && it.wholePage })
        h.assertConverged("on the new page")
    }

    @Test
    fun aLateEndOfAnEarlierScrubDoesNotEndTheNextOne() {
        val h = Harness()
        h.rebuildSession()
        h.showPreview("p1", scrub = 1)
        h.showPreview("p2", scrub = 2) // the next scrub starts before the first one's end lands
        val writes = h.writes.size
        h.endPreview(scrub = 1) // ignored: scrub 2 owns the surface
        assertEquals(writes, h.writes.size)
        assertFalse(h.device.input)
        assertTrue(h.controller.retainPreview(owner = 2, target = "page-p2"))
        h.endPreview(scrub = 2)
        assertFalse(h.controller.retainPreview(owner = 2, target = "page-p2"))
        assertTrue(h.pageWrites().last().wholePage)
        h.assertConverged("after scrub 2")
    }

    @Test
    fun anEarlierScrubCannotEndAPreviewReusedByTheNextOne() {
        val h = Harness()
        h.rebuildSession()
        h.showPreview("p1", scrub = 1)
        val writes = h.writes.size

        assertFalse(h.controller.retainPreview(owner = 2, target = "page-p2"))
        assertTrue(h.controller.retainPreview(owner = 2, target = "page-p1"))
        h.previewOwner = 2
        assertFalse(h.controller.retainPreview(owner = 1, target = "page-p1"))
        h.endPreview(scrub = 1)

        assertEquals(writes, h.writes.size)
        assertFalse(h.device.input)
        h.endPreview(scrub = 2)
        assertTrue(h.pageWrites().last().wholePage)
        h.assertConverged("after the second scrub")
    }

    @Test
    fun aNextScrubEndingBeforeItsPreviewEndsTheOneKeptUp() {
        val h = Harness()
        h.rebuildSession()
        h.showPreview("p1", scrub = 1) // kept up while its chosen page opens
        h.endPreview(scrub = 2) // the next scrub ends, choosing nothing, before it showed a preview
        assertTrue(h.pageWrites().last().wholePage)
        h.assertConverged("after scrub 2")
    }

    @Test
    fun aFailedEndOfPreviewKeepsThePenOffUntilThePageIsShown() {
        val h = Harness()
        h.rebuildSession()
        h.showPreview("p1")
        h.surfaceValid = false
        h.endPreview()
        assertFalse("the pen waits for the page", h.device.input)
        h.surfaceValid = true
        h.pageChanged(box) // the next event
        assertTrue("the whole page, not just box", h.pageWrites().last().let { it.ok && it.wholePage })
        assertFalse("a post after a failure settles first", h.device.input)
        h.timer.advanceBy(PAUSE - 1)
        assertFalse(h.device.input)
        h.timer.advanceBy(1)
        h.assertConverged("after the page was shown")
    }

    @Test
    fun aPreviewCanBeRetainedOnlyAfterItIsPosted() {
        val h = Harness()
        h.rebuildSession()
        h.surfaceValid = false
        h.showPreview("p1") // fails: a release now must not keep it up for the page to open
        assertFalse(h.controller.retainPreview(owner = 1, target = "page-p1"))
        h.surfaceValid = true
        h.timer.advanceBy(500) // the retry shows it
        assertTrue(h.controller.retainPreview(owner = 1, target = "page-p1"))
    }

    @Test
    fun theEndOfAPreviewStartsAFreshRunOfRecovery() {
        val h = Harness()
        h.rebuildSession()
        h.surfaceValid = false
        h.showPreview("p1") // fails, and so do all its recovery wakes
        h.timer.advanceUntilIdle()
        h.endPreview() // its first write fails too
        h.surfaceValid = true
        h.timer.advanceBy(500)
        assertTrue("recovered without another event", h.pageWrites().last().let { it.ok && it.wholePage })
    }

    @Test
    fun aNewPreviewOwnerStartsAFreshRunOfRecovery() {
        val h = Harness()
        h.rebuildSession()
        h.surfaceValid = false
        h.pageChanged(box) // fails, and so do all its recovery wakes
        h.timer.advanceUntilIdle()
        h.scrub = 2
        h.showPreview("p1") // a scrub starts; its first write fails too
        h.surfaceValid = true
        h.timer.advanceBy(500)
        assertEquals("recovered without another event", "p1", h.writes.last().preview)
        assertTrue(h.writes.last().ok)
    }

    @Test
    fun aNewSurfaceStartsAFreshRunOfRecovery() {
        val h = Harness()
        h.rebuildSession()
        h.surfaceValid = false
        h.pageChanged(box) // fails, and so do all its recovery wakes
        h.timer.advanceUntilIdle()
        h.closeSession()
        h.rebuildSession() // its first write fails too
        h.surfaceValid = true
        h.timer.advanceBy(500)
        assertTrue("recovered without another event", h.pageWrites().last().let { it.ok && it.wholePage })
    }

    @Test
    fun aFailedPreviewIsReplacedByTheNextOne() {
        val h = Harness()
        h.rebuildSession()
        h.surfaceValid = false
        h.showPreview("p1")
        h.surfaceValid = true
        h.showPreview("p2") // scrubbing goes on
        assertEquals("p2", h.writes.last().preview)
        assertTrue(h.writes.last().ok)
    }

    @Test
    fun aRebuiltSurfaceShowsThePreviewAgain() {
        val h = Harness()
        h.rebuildSession()
        h.showPreview("p1")
        h.closeSession()
        h.rebuildSession()
        assertEquals("p1", h.writes.last().preview)
        assertFalse(h.device.input)
    }
}
