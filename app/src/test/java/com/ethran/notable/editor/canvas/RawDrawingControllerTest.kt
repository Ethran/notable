package com.ethran.notable.editor.canvas

import com.ethran.notable.editor.utils.Eraser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The controller's rules, checked at every write and every SDK call against fakes of the panel
 * and the SDK. A random test drives the same events production sends (strokes, erases, menus, page
 * changes, previews and their ends, surface teardown, failed writes, late callbacks) in any order,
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
        var sessions = 0
        var render = false
        var input = false

        /** Set after the last [resetPenDefaults]. */
        var setup: PenSetup? = null

        /** Called before input changes, with the new value. */
        var beforeInputChange: (Boolean) -> Unit = {}

        /** Called when the firmware drops its layer, and with it what only that shows. */
        var onRenderOff: () -> Unit = {}

        override fun setDrawingEnabled(enabled: Boolean) {
            setRenderEnabled(enabled)
            setInputEnabled(enabled)
            resetPenDefaults()
        }

        override fun setRenderEnabled(enabled: Boolean) {
            if (!created || render == enabled) return
            if (enabled) assertTrue("render on without input (frozen screen)", input)
            render = enabled
            if (!enabled) onRenderOff()
        }

        override fun setInputEnabled(enabled: Boolean) {
            if (!created || input == enabled) return
            if (enabled) assertTrue("input on before the pen is configured", setup != null)
            beforeInputChange(enabled)
            input = enabled
        }

        override fun resetPenDefaults() {
            assertFalse("pen defaults reset with input on", input && created)
            setup = null
        }

        override fun configure(setup: PenSetup) {
            assertFalse("the area moved with the pen on", input)
            this.setup = setup
        }

        override fun openSession(area: PenArea) {
            render = false
            input = false
            created = true
            sessions++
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

    /** The controller, with a panel that behaves as measured on a BOOX. */
    private class Harness {
        val timer = FakeTimer()
        val device = FakePenDevice()
        var wanted = true

        /** The tool in use, by its width. */
        var tool = 1
        private val setup
            get() = PenSetup(LiveStroke(0, tool.toFloat(), 0), Eraser.PEN, PenArea(ScreenArea(0, 5, 100, 100), ScreenArea(0, 0, 100, 5)))

        /** Between surfaceCreated and surfaceDestroyed. */
        private var surfaceExists = false

        /** Whether the surface takes posts. */
        var surfaceValid = true

        /** The preview QuickNav shows; null: the page owns the surface. */
        var preview: String? = null
        val writes = mutableListOf<Write>()

        // --- The panel ---

        /** Page changes not yet known to be on the panel (null: the whole page). */
        val pending = mutableListOf<ScreenArea?>()

        /** The pen has touched the screen: only its ink and forced posts get through. */
        private var frozen = false

        /** Strokes only the firmware shows: gone when it drops its layer, unless posted by then. */
        private val ink = mutableListOf<ScreenArea>()

        /** The UI around the page changed while the panel was frozen: the next post brings it along. */
        private var uiUnseen = false

        /** A touch before this loses a picture on its way to the panel. */
        private var settlesAt = 0L

        // What the current task did.
        private var taskDepth = 0
        private var quickErase = false
        private var uiChange = false
        private var wantedReported = false

        val controller = RawDrawingController<String>(
            pen = device,
            drawingWanted = { wanted },
            penSetup = { setup },
            postToSurface = { area, preview, force ->
                writes += Write(timer.now, area, preview, force, surfaceValid, device.input, device.render)
                assertTrue("write without a session", device.created)
                assertTrue("write to a destroyed surface", surfaceExists)
                if (preview == null) {
                    assertEquals("page written over a preview", null, this.preview)
                } else {
                    assertEquals("a preview not asked for", this.preview, preview)
                }
                assertEquals("forced only through a frozen panel", frozen, force)
                if (!force) assertFalse("plain post under the firmware render", device.render)
                if (force) assertFalse("forced push with input on", device.input)
                if (surfaceValid) posted(area, preview, force)
                surfaceValid
            },
            timer = timer,
            checkThread = {},
            log = {},
        )

        init {
            device.beforeInputChange = { on ->
                if (on) assertTrue("pen back while a picture is on its way", timer.now >= settlesAt && !uiChange)
            }
            device.onRenderOff = {
                frozen = false
                pending += ink
                ink.clear()
            }
        }

        private fun posted(area: ScreenArea?, preview: String?, force: Boolean) {
            uiUnseen = false
            if (preview != null) return
            pending.removeAll { covers(area, it) }
            ink.removeAll { covers(area, it) }
            val quick = force && quickErase && !uiChange
            settlesAt = maxOf(settlesAt, timer.now + if (quick) QUICK_PEN_PAUSE_MS else PEN_PAUSE_MS)
        }

        /** Runs [events] as one main-thread task; then what is due runs, such as the pass they asked for. */
        fun task(events: () -> Unit) {
            taskDepth++
            events()
            if (--taskDepth > 0) return
            timer.runDue()
            if (uiChange) {
                if (surfaceValid && device.created) assertFalse("a UI change nobody sees", uiUnseen)
                if (!device.input) settlesAt = maxOf(settlesAt, timer.now + QUICK_PEN_PAUSE_MS)
            }
            if (wantedReported) assertFalse("pen on although not wanted", device.input && !wanted)
            quickErase = false
            uiChange = false
            wantedReported = false
        }

        // The events production sends, each noting the page change it makes. Each is a task of its
        // own, unless it is called in [task].

        /** The surface is created, or gets another size. */
        fun openSession() = task {
            surfaceExists = true
            newLayer()
            controller.openSession()
        }

        fun closeSession() = task {
            surfaceExists = false
            newLayer()
            controller.closeSession()
        }

        private fun newLayer() {
            frozen = false
            ink.clear()
            pending += null
        }

        /** The editor opens: the page is shown, and the pen has come on. */
        fun open() {
            openSession()
            timer.advanceBy(PEN_PAUSE_MS)
            assertTrue(device.input)
        }

        /** The toolbar or a menu changes, and [wanted] with it. */
        fun uiChanged(wanted: Boolean = this.wanted) = task {
            this.wanted = wanted
            uiChange = true
            wantedReported = true
            if (frozen) uiUnseen = true
            controller.uiChanged()
        }

        /** Another pen or colour is picked, or the toolbar opens. */
        fun toolChanged() = task {
            tool++
            uiChanged()
        }

        /** The page starts to move or has settled, fast refresh starts, the page has loaded. */
        fun drawingWantedChanged(wanted: Boolean) = task {
            this.wanted = wanted
            wantedReported = true
            controller.drawingWantedChanged()
        }

        fun pageChanged(area: ScreenArea?) = task {
            pending += area
            controller.pageChanged(area)
        }

        /** The page changes in a way nobody waits for. */
        fun pageChangedLate(area: ScreenArea?) = task {
            pending += area
            controller.canWait { controller.pageChanged(area) }
        }

        /** The same for the UI: a message comes or goes. */
        fun uiChangedLate() = task {
            if (frozen) uiUnseen = true
            controller.uiChanged(canWait = true)
        }

        /** The pen goes down. */
        fun touch() = task {
            if (device.input) frozen = true
            controller.penTouched()
        }

        fun lift() = task { controller.penLifted() }

        /** A stroke's points arrive; the firmware shows it if the pen is still on, else the app does. */
        fun strokeHandled(area: ScreenArea) = task {
            if (controller.enabled) ink += area else pending += area
            controller.drawnByPen { controller.pageChanged(area) }
        }

        fun stroke(area: ScreenArea) {
            touch()
            lift()
            strokeHandled(area)
        }

        /** An erase, a lasso or a dropped stroke, with its [track]; without the pen that is gone already. */
        fun erase(track: ScreenArea, quick: Boolean = false) = task {
            touch()
            lift()
            if (controller.enabled) {
                pending += track
                if (quick) quickErase = true
            }
            controller.clearTrack(track, quick)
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
            if (device.input) assertEquals("$step: the pen draws as another tool", setup, device.setup)
            if (preview != null) assertFalse("$step: pen on over a preview", device.input)
        }

        fun assertConverged(step: String) {
            timer.advanceUntilIdle()
            val expected = device.created && wanted && preview == null
            assertEquals("$step: pen converges", expected, device.input)
            assertTrue("$step: page changes never shown: $pending", pending.isEmpty() || !device.created)
            assertFalse("$step: a UI change never shown", uiUnseen && device.created)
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
            h.openSession()
            // The collector reports a change one dispatch later; other work can run in between.
            var uiChangePending = false
            val trace = mutableListOf<String>()
            fun event(id: Int): String = when (random.nextInt(34)) {
                in 0..4 -> {
                    h.wanted = !h.wanted
                    uiChangePending = true
                    "wanted=${h.wanted}"
                }
                5 -> { h.uiChanged(); "uiChanged" }
                6 -> { h.toolChanged(); "toolChanged" }
                in 7..10 -> {
                    val a = if (random.nextInt(3) == 0) null else area(random)
                    h.pageChanged(a)
                    "pageChanged($a)"
                }
                in 11..13 -> {
                    val a = area(random)
                    val quick = random.nextBoolean()
                    h.erase(a, quick)
                    "erase($a, $quick)"
                }
                14, 15 -> { h.openSession(); "openSession" }
                16 -> { h.closeSession(); "closeSession" }
                17 -> {
                    h.surfaceValid = !h.surfaceValid
                    "surfaceValid=${h.surfaceValid}"
                }
                18, 19 -> {
                    // A new scrub, often before the end of the last one is handled.
                    h.scrub++
                    val token = "preview$id"
                    h.showPreview(token)
                    "showPreview(${h.scrub}, $token)"
                }
                20 -> { h.endPreview(); "endPreview(${h.scrub})" }
                21 -> { h.endPreview(h.scrub - 1); "late endPreview(${h.scrub - 1})" }
                22, 23 -> {
                    h.drawingWantedChanged(!h.wanted)
                    "drawingWantedChanged(${h.wanted})"
                }
                24 -> { h.touch(); "touch" }
                25 -> { h.lift(); "lift" }
                26, 27 -> {
                    val a = if (random.nextBoolean()) null else area(random)
                    h.pageChangedLate(a)
                    "pageChangedLate($a)"
                }
                28 -> { h.uiChangedLate(); "uiChangedLate" }
                else -> {
                    // Also a late one, handled after the pen went off.
                    val a = area(random)
                    h.stroke(a)
                    "stroke($a)"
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
                    if (uiChangePending && random.nextInt(3) != 0) {
                        h.uiChanged()
                        uiChangePending = false
                    }
                }
                h.assertInvariants("seed $seed, after ${trace.joinToString()}")
            }
            // Scrubbing ends (whichever way), the surface works and is there, the collector catches up.
            h.previewOwner?.let { h.endPreview(it) }
            h.surfaceValid = true
            if (!h.device.created) h.openSession()
            if (uiChangePending) h.uiChanged()
            h.lift()
            // Recovery gives up on what kept failing; any later event writes it.
            if (h.writes.any { !it.ok }) h.pageChanged(ScreenArea(0, 0, 1, 1))
            val step = "seed $seed, at the end of ${trace.joinToString()}"
            h.assertConverged(step)
            h.assertInvariants(step)
        }
    }

    // --- Pen on and off ---

    @Test
    fun openingASessionShowsThePageThenTurnsThePenOn() {
        val h = Harness()
        h.openSession()
        assertTrue(h.writes.single().wholePage)
        assertFalse("the page is on its way to the panel", h.device.input)
        h.timer.advanceBy(PEN_PAUSE_MS)
        assertTrue(h.device.input)
        assertTrue(h.device.render)
    }

    /** The commonest case of all: nothing to show, so nothing flickers. */
    @Test
    fun aMenuOverAPageNotWrittenOnPostsNothing() {
        val h = Harness()
        h.open()
        val writes = h.writes.size
        h.uiChanged(wanted = false)
        assertFalse(h.device.input)
        h.timer.advanceBy(1_000)
        h.uiChanged(wanted = true)
        assertFalse("the menu is still on the panel", h.device.input)
        h.timer.advanceBy(QUICK_PEN_PAUSE_MS)
        assertTrue(h.device.input)
        assertEquals(writes, h.writes.size)
    }

    @Test
    fun aMenuAfterWritingPostsTheInkBeforeTheFirmwareLayerIsDropped() {
        val h = Harness()
        h.open()
        h.stroke(box)
        val before = h.writes.size
        h.uiChanged(wanted = false)
        val w = h.writes.drop(before).single()
        assertEquals("only the ink", box, w.area)
        assertTrue("forced through while the firmware still shows its layer", w.force && w.render)
        assertFalse("without taking more input", w.input)
        assertFalse(h.device.input)
    }

    /** The firmware shows part of a stroke the app knows nothing of yet. */
    @Test
    fun aMenuWhileThePenIsDownPostsTheWholePage() {
        val h = Harness()
        h.open()
        h.touch()
        h.uiChanged(wanted = false)
        assertTrue(h.writes.last().let { it.wholePage && it.force })
    }

    @Test
    fun anotherPenPickedAfterWritingShowsInTheToolbarAndThePenComesBack() {
        val h = Harness()
        h.open()
        h.stroke(box)
        h.uiChanged() // the harness checks that the toolbar gets through
        assertFalse(h.device.input)
        h.timer.advanceBy(PEN_PAUSE_MS)
        assertTrue(h.device.input)
    }

    @Test
    fun anotherPenPickedBeforeWritingLeavesThePenOn() {
        val h = Harness()
        h.open()
        val writes = h.writes.size
        h.uiChanged()
        assertTrue(h.device.input)
        assertEquals(writes, h.writes.size)
    }

    /** The pen is off while a pan or zoom moves the page; the last step reaches the panel before it comes back. */
    @Test
    fun theEndOfAMovePostsNothingAndThePenComesBackWhenThePageHasSettled() {
        val h = Harness()
        h.open()
        h.drawingWantedChanged(false) // a finger moves it
        assertFalse("off while the page moves", h.device.input)
        h.timer.advanceBy(1_000)
        h.pageChanged(null) // the last step of the gesture
        assertFalse(h.device.input)
        val writes = h.writes.size
        h.drawingWantedChanged(true)
        h.timer.advanceBy(PEN_PAUSE_MS - 1)
        assertFalse("off while the post settles", h.device.input)
        h.timer.advanceBy(1)
        assertTrue(h.device.input)
        assertEquals("the page is on the panel already", writes, h.writes.size)
    }

    @Test
    fun thePenIsConfiguredBeforeItsInputComesOn() {
        val h = Harness()
        // The fake fails if input comes on unarmed or the pen is reset with input on.
        h.open()
        h.uiChanged(wanted = false)
        h.uiChanged(wanted = true)
        h.assertConverged("after a menu")
    }

    /** A zoom, or the toolbar opening: with nothing written, nothing has to be posted for it. */
    @Test
    fun aPenThatHasTouchedNothingTakesANewSetupWithoutAPost() {
        val h = Harness()
        h.open()
        val writes = h.writes.size
        h.tool++
        h.drawingWantedChanged(true)
        assertTrue("at once", h.device.input)
        h.assertInvariants("after the new setup")
        assertEquals(writes, h.writes.size)
    }

    /** Android reports a surface created and then its size: opening a session takes over 50 ms. */
    @Test
    fun aSurfaceCreatedAndResizedInOneTaskOpensOneSession() {
        val h = Harness()
        h.task {
            h.openSession()
            h.openSession()
        }
        assertEquals(1, h.device.sessions)
    }

    // --- Page changes while the pen draws ---

    @Test
    fun aPageChangeTurnsThePenOffUntilThePostHasSettled() {
        val h = Harness()
        h.open()
        h.pageChanged(box) // an undo, the line tool, a selection
        val w = h.writes.last()
        assertEquals("only what changed", box, w.area)
        assertFalse("nothing holds the panel", w.force)
        assertFalse(h.device.input)
        h.timer.advanceBy(PEN_PAUSE_MS - 1)
        assertFalse("off while the post settles", h.device.input)
        h.timer.advanceBy(1)
        assertTrue(h.device.input)
    }

    @Test
    fun pageChangesDuringTheHoldExtendIt() {
        val h = Harness()
        h.open()
        h.pageChanged(null) // a scroll starts
        h.timer.advanceBy(200)
        h.pageChanged(null) // and goes on
        h.timer.advanceBy(PEN_PAUSE_MS - 1)
        assertFalse(h.device.input)
        h.timer.advanceBy(1)
        assertTrue(h.device.input)
    }

    @Test
    fun theEndOfAHoldFollowsTheLatestIntent() {
        val h = Harness()
        h.open()
        h.pageChanged(null) // the pen is held off
        h.wanted = false // a popup opened; its collector has not reported it yet
        h.timer.advanceUntilIdle()
        assertFalse("not back over the popup", h.device.input)
        h.uiChanged()
        h.uiChanged(wanted = true)
        h.assertConverged("after the popup closed")
    }

    @Test
    fun aQuickChangeBringsThePenBackSooner() {
        val h = Harness()
        h.open()
        h.erase(box, quick = true)
        assertEquals(box, h.writes.last().area)
        h.timer.advanceBy(QUICK_PEN_PAUSE_MS - 1)
        assertFalse(h.device.input)
        h.timer.advanceBy(1)
        assertTrue(h.device.input)
    }

    /** An erased stroke and the eraser's track, a selection and the lasso's: one post, one pause. */
    @Test
    fun changesOfOneTaskAreShownInOnePost() {
        val h = Harness()
        h.open()
        val writes = h.writes.size
        h.task {
            h.pageChanged(box)
            h.erase(otherBox)
        }
        assertEquals(box.union(otherBox), h.writes.drop(writes).single().area)
    }

    // --- What can wait ---

    /** A sharper background or a message in the middle of a word: the pen stays on. */
    @Test
    fun whatCanWaitIsShownOnceThePenHasRested() {
        val h = Harness()
        h.open()
        h.stroke(otherBox)
        h.touch()
        val writes = h.writes.size
        h.pageChangedLate(box)
        h.uiChangedLate()
        h.timer.advanceBy(5_000)
        assertEquals("the pen is down", writes, h.writes.size)
        h.lift()
        h.strokeHandled(otherBox)
        h.timer.advanceBy(PEN_REST_MS - 1)
        h.stroke(otherBox)
        h.timer.advanceBy(PEN_REST_MS - 1)
        assertEquals("the pen has not rested", writes, h.writes.size)
        assertTrue(h.device.input)
        h.timer.advanceBy(1)
        assertEquals("with the ink", box.union(otherBox), h.writes.drop(writes).single().area)
        h.timer.advanceBy(PEN_PAUSE_MS)
        h.stroke(box)
        h.uiChangedLate()
        h.assertConverged("after a message alone")
    }

    @Test
    fun whatCanWaitIsShownWithWhateverEndsThePenFirst() {
        val h = Harness()
        h.open()
        h.stroke(box)
        h.pageChangedLate(null)
        h.erase(otherBox, quick = true)
        assertTrue(h.writes.last().let { it.wholePage && it.force })
        val writes = h.writes.size
        h.assertConverged("after the erase")
        assertEquals("nothing left to show", writes, h.writes.size)
    }

    @Test
    fun whatCanWaitDoesNotWaitForAPenThatHasTouchedNothing() {
        val h = Harness()
        h.open()
        h.pageChangedLate(box)
        assertEquals(box, h.writes.last().area)
    }

    // --- Writes that fail ---

    @Test
    fun aWriteThatFailsOnceIsRecoveredOnAnIdleCanvas() {
        val h = Harness()
        h.open()
        h.surfaceValid = false
        h.pageChanged(box)
        h.timer.advanceBy(PEN_PAUSE_MS)
        assertFalse("the pen waits for the page", h.device.input)
        h.surfaceValid = true
        h.timer.advanceBy(500) // no editor event: the recovery wake
        assertTrue(h.pageWrites().last().let { it.ok && it.area == box })
        h.assertConverged("after the recovery")
    }

    /** The forced post of a stroke and an erase fails: both are written later, and settle then. */
    @Test
    fun aFailedForcedPostIsWrittenByTheNextEvent() {
        val h = Harness()
        h.open()
        h.stroke(otherBox)
        h.surfaceValid = false
        h.erase(box, quick = true)
        h.surfaceValid = true
        h.uiChanged(wanted = false) // a popup opens during the pause
        assertTrue(h.pageWrites().last().let { it.ok && it.area == box.union(otherBox) })
        h.uiChanged(wanted = true)
        h.timer.advanceBy(PEN_PAUSE_MS - 1)
        assertFalse("off while that post settles", h.device.input)
        h.assertConverged("after the popup")
    }

    // --- Strokes only the firmware shows ---

    @Test
    fun theEndOfThePenAlsoPostsTheStrokesOnlyTheFirmwareShows() {
        val h = Harness()
        h.open()
        h.stroke(otherBox)
        h.pageChanged(box)
        assertEquals(box.union(otherBox), h.writes.last().area)
        h.timer.advanceUntilIdle()
        h.pageChanged(box)
        assertEquals("the stroke is on the panel now", box, h.writes.last().area)
    }

    @Test
    fun aStrokeHandledAfterThePenWentOffIsPostedByTheApp() {
        val h = Harness()
        h.open()
        h.touch()
        h.uiChanged(wanted = false) // a popup opened right after the stroke, before its points were handled
        h.strokeHandled(box)
        assertEquals(box, h.writes.last().area)
        assertTrue(h.pending.isEmpty())
    }

    // --- QuickNav previews ---

    @Test
    fun nothingWritesThePageWhileAPreviewOwnsTheSurface() {
        val h = Harness()
        h.open()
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
        h.open()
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
        h.open()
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
        h.open()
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
        h.open()
        h.showPreview("p1", scrub = 1) // kept up while its chosen page opens
        h.endPreview(scrub = 2) // the next scrub ends, choosing nothing, before it showed a preview
        assertTrue(h.pageWrites().last().wholePage)
        h.assertConverged("after scrub 2")
    }

    @Test
    fun aFailedEndOfPreviewKeepsThePenOffUntilThePageIsShown() {
        val h = Harness()
        h.open()
        h.showPreview("p1")
        h.surfaceValid = false
        h.endPreview()
        assertFalse("the pen waits for the page", h.device.input)
        h.surfaceValid = true
        h.pageChanged(box) // the next event
        assertTrue("the whole page, not just box", h.pageWrites().last().let { it.ok && it.wholePage })
        assertFalse("a post after a failure settles first", h.device.input)
        h.timer.advanceBy(PEN_PAUSE_MS - 1)
        assertFalse(h.device.input)
        h.timer.advanceBy(1)
        h.assertConverged("after the page was shown")
    }

    @Test
    fun aPreviewCanBeRetainedOnlyAfterItIsPosted() {
        val h = Harness()
        h.open()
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
        h.open()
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
        h.open()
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
        h.open()
        h.surfaceValid = false
        h.pageChanged(box) // fails, and so do all its recovery wakes
        h.timer.advanceUntilIdle()
        h.closeSession()
        h.openSession() // its first write fails too
        h.surfaceValid = true
        h.timer.advanceBy(500)
        assertTrue("recovered without another event", h.pageWrites().last().let { it.ok && it.wholePage })
    }

    @Test
    fun aFailedPreviewIsReplacedByTheNextOne() {
        val h = Harness()
        h.open()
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
        h.open()
        h.showPreview("p1")
        h.closeSession()
        h.openSession()
        assertEquals("p1", h.writes.last().preview)
        assertFalse(h.device.input)
    }
}
