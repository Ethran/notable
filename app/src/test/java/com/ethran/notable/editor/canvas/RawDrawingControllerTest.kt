package com.ethran.notable.editor.canvas

import com.ethran.notable.editor.utils.Eraser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** How long a picture is on its way to the panel, and how long the UI takes to draw one. */
private const val PICTURE_MS = 120L
private const val FRAME_MS = 30L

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

        /** Calls of [configure]: each takes some 8 ms. */
        var timesConfigured = 0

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
            if (input) assertEquals("the area moved with the pen on", this.setup?.area, setup.area)
            this.setup = setup
            timesConfigured++
        }

        override fun setStrokeColor(color: Int) {
            setup = setup?.let { it.copy(stroke = it.stroke.copy(color = color)) }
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
        val rough: Boolean,
        val dots: Int?,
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
        private var toolbarHeight = 5
        private val setup
            get() = PenSetup(
                LiveStroke(0, tool.toFloat(), 0), Eraser.PEN,
                PenArea(ScreenArea(0, toolbarHeight, 100, 100), ScreenArea(0, 0, 100, toolbarHeight)),
            )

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

        /** The pen, on, is on the screen. */
        private var penDown = false

        /** Shown in black and white so far. */
        private val rough = mutableListOf<ScreenArea?>()

        /** Another page has come, and the panel still shows the last one. */
        private var replaced = false

        /** The dots of a fading step are on the page. */
        private var dotted = false

        /** Everything is shown rough, and sooner: the page moves. */
        var fast = false
            private set

        /** The controller has asked to keep what the page shows before it changes. */
        private var oldKept = false

        /** What the controller has called new to the panel: no rough picture shows greys there. */
        private val markedNew = mutableListOf<ScreenArea?>()

        /** Strokes only the firmware shows: gone when the panel takes pictures again, unless posted by then. */
        private val ink = mutableListOf<ScreenArea>()

        /** What changed in the UI around the page is not on the panel: the next post brings it along. */
        private var uiUnseen = false

        /** Somebody waits for what changed: it has to show as soon as the pen is off the screen. */
        private var urgent = false

        /** The same for the page alone. */
        private var pageUrgent = false

        /** A track of the pen is to go, and whether one is as dark as ink. */
        private var trackGoes = false
        private var darkTrack = false

        /** The pen, off now, has to stay off until this: a picture is on its way to the panel. */
        private var settlesAt = 0L

        /** What is on its way until [arrivesAt]: a touch before that loses it, and the UI's change too. */
        private val onTheWay = mutableListOf<ScreenArea?>()
        private var arrivesAt = 0L

        /** The same for the page alone: a pen that comes near waits for that. */
        private var pageArrivesAt = 0L

        // What the current task did.
        private var taskDepth = 0
        private var wantedReported = false

        /** The pen may still lack its tool: the pass that gives it comes after the task. */
        private var toolDue = false

        val controller = RawDrawingController<String>(
            pen = device,
            drawingWanted = { wanted },
            penSetup = { setup },
            postToSurface = { area, picture, force ->
                val preview = (picture as? Picture.Preview)?.bitmap
                val rough = picture == Picture.RoughPage
                val dots = (picture as? Picture.DottedPage)?.step
                writes += Write(timer.now, area, preview, force, rough, dots, surfaceValid, device.input, device.render)
                assertTrue("write without a session", device.created)
                assertTrue("write to a destroyed surface", surfaceExists)
                if (preview == null) {
                    assertEquals("page written over a preview", null, this.preview)
                } else {
                    assertEquals("a preview not asked for", this.preview, preview)
                }
                assertEquals("forced only through a frozen panel", frozen, force)
                if (dots != null) {
                    assertTrue("dots over what is still to show", pending.isEmpty() && this.rough.isEmpty())
                    assertFalse("dots that the pen keeps off the panel", frozen)
                }
                else if (dotted) assertTrue("dots left around it", preview != null || area == null)
                if (fast && !device.input) assertTrue("slower than fast refresh", !rough && dots == null)
                if (rough) {
                    assertTrue("rough only with the pen on, or all of it", device.input || replaced || dotted || null in this.rough)
                    assertTrue("another page with greys", !replaced || null in markedNew)
                    assertTrue("new ink with greys", ink.all { stroke -> markedNew.any { covers(it, stroke) } })
                }
                if (device.input && (pageUrgent || trackGoes)) assertEquals(
                    "rough first, unless ink has to go that the page never had", (pageUrgent || dotted) && !darkTrack, rough
                )
                assertFalse("a post under a stroke", penDown)
                // A failed one is retried later.
                if (surfaceValid) {
                    dotted = dots != null
                    replaced = false
                    posted(area, preview, rough)
                } else {
                    urgent = false
                    pageUrgent = true // the page has to show all of it now, also where the track was
                }
                surfaceValid
            },
            keepOld = { oldKept = true },
            markNew = { markedNew += it },
            timer = timer,
            fastRefresh = { fast },
            checkThread = {},
            log = {},
        )

        init {
            device.beforeInputChange = { on ->
                if (on) assertTrue("pen back while a picture is on its way", timer.now >= settlesAt)
                else penDown = false
            }
            device.onRenderOff = { thaw() }
        }

        /** The panel takes pictures again, without the ink that only the firmware showed. */
        private fun thaw() {
            frozen = false
            pending += ink
            ink.clear()
        }

        private fun posted(area: ScreenArea?, preview: String?, rough: Boolean) {
            uiUnseen = false
            urgent = false
            pageUrgent = false
            trackGoes = false
            darkTrack = false
            if (preview != null) return
            if (!rough) markedNew.clear()
            if (rough) this.rough += area else this.rough.removeAll { covers(area, it) }
            if (timer.now >= pageArrivesAt) onTheWay.clear()
            arrivesAt = timer.now + PICTURE_MS
            pageArrivesAt = arrivesAt
            onTheWay += (pending + ink).filter { covers(area, it) }
            pending.removeAll { covers(area, it) }
            ink.removeAll { covers(area, it) }
            thaw()
            if (!device.input) settlesAt = timer.now + PEN_PAUSE_MS
        }

        /** Runs [events] as one main-thread task; then what is due runs, such as the pass they asked for. */
        fun task(events: () -> Unit) {
            taskDepth++
            events()
            if (--taskDepth > 0) return
            timer.runDue()
            if (surfaceValid && device.created && !penDown) assertFalse("a change nobody sees", urgent)
            if (wantedReported) assertFalse("pen on although not wanted", device.input && !wanted)
            wantedReported = false
            toolDue = false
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
            penDown = false
            toolDue = true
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
            wantedReported = true
            if (frozen || dotted) urgent = true
            uiDrawn()
            if (!device.input) settlesAt = maxOf(settlesAt, timer.now + PEN_PAUSE_MS)
            controller.uiChanged()
        }

        /** The UI draws what changed in it. */
        private fun uiDrawn() {
            if (frozen) uiUnseen = true else arrivesAt = maxOf(arrivesAt, timer.now + FRAME_MS + PICTURE_MS)
        }

        /** Another pen or colour is picked. */
        fun toolChanged() = task {
            tool++
            toolDue = true
            uiChanged()
        }

        /** The toolbar opens or closes: the pen gets another area. */
        fun toolbarMoved() = task {
            toolbarHeight = 5 - toolbarHeight
            toolDue = true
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
            urgent = urgent || preview == null
            pageUrgent = true
            changePage(area, keepsOld = device.input)
        }

        /** Another page takes the place of the one shown. */
        fun pageReplaced() = task {
            pending += null
            urgent = urgent || preview == null
            replaced = true
            controller.pageReplaced()
        }

        /** The page begins to move. */
        fun moves() = task {
            fast = true
            wanted = false
            wantedReported = true
            controller.drawingWantedChanged()
        }

        /** It has moved: it is shown once more, no longer rough, and has left ghosts. */
        fun moved() = task {
            fast = false
            wanted = true
            wantedReported = true
            pending += null
            urgent = urgent || preview == null
            controller.pageChanged(null)
            controller.fadeGhosts()
        }

        /** The page is drawn again in [area]. The rough picture that may follow needs the old one. */
        private fun changePage(area: ScreenArea?, keepsOld: Boolean) {
            oldKept = false
            if (area != null) {
                controller.pageChanging(area)
                assertEquals("the old picture is kept", keepsOld, oldKept)
            }
            controller.pageChanged(area)
        }

        /** The page changes in a way nobody waits for. */
        fun pageChangedLate(area: ScreenArea?) = task {
            pending += area
            controller.canWait { changePage(area, keepsOld = device.input) }
        }

        /** The same for the UI: a message comes or goes. */
        fun uiChangedLate() = task {
            uiDrawn()
            controller.uiChanged(canWait = true)
        }

        /** The pen comes near the screen: nothing is worth a stroke without its beginning, or on dots. */
        fun near() = task {
            settlesAt = minOf(settlesAt, pageArrivesAt)
            if (dotted) urgent = true
            controller.penNear()
        }

        /** The pen goes down, to draw or with its eraser. */
        fun touch(erasing: Boolean = false) = task {
            if (device.input) {
                if (!toolDue && !penDown) assertEquals("the pen draws as another tool", setup, device.setup)
                frozen = true
                penDown = true
                if (timer.now < pageArrivesAt) pending += onTheWay
                if (timer.now < arrivesAt) uiUnseen = true
                pageArrivesAt = 0
                arrivesAt = 0
            }
            controller.penTouched(erasing)
            if (device.input && erasing) assertEquals("the track's colour", ERASER_TRACK_COLOR, device.setup?.stroke?.color)
        }

        fun lift() = task {
            penDown = false
            toolDue = true
            controller.penLifted()
        }

        /** A stroke's points arrive; the firmware shows it if the pen is still on, else the app does. */
        fun strokeHandled(area: ScreenArea) = task {
            if (controller.enabled) ink += area else pending += area
            controller.drawnByPen { changePage(area, keepsOld = false) }
        }

        /** The SDK sends the points of a stroke before its end. */
        fun stroke(area: ScreenArea) {
            touch()
            strokeHandled(area)
            lift()
        }

        /**
         * The points of an erase, a lasso or a dropped stroke arrive: its [track] is to go, and what it
         * [erased]. Without the pen the track is gone already.
         */
        fun trackHandled(track: ScreenArea, faint: Boolean = true, erased: ScreenArea? = null) = task {
            if (erased != null) pageChanged(erased)
            if (controller.enabled) {
                pending += track
                urgent = true
                trackGoes = true
                if (!faint) darkTrack = true
            }
            controller.clearTrack(track, faint)
        }

        fun erase(track: ScreenArea, faint: Boolean = true, erased: ScreenArea? = track) {
            touch(erasing = true)
            trackHandled(track, faint, erased)
            lift()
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
                urgent = true
            }
            assertEquals("ends its own preview only", ends, controller.endPreview(scrub))
        }

        fun pageWrites() = writes.filter { it.preview == null }

        /** Holds after every event. */
        fun assertInvariants(step: String) {
            assertEquals("$step: input and render together", device.input, device.render)
            assertEquals("$step: record matches the device", device.input, controller.enabled)
            if (device.input && !penDown) assertEquals("$step: the pen draws as another tool", setup, device.setup)
            if (preview != null) assertFalse("$step: pen on over a preview", device.input)
        }

        fun assertConverged(step: String) {
            timer.advanceUntilIdle()
            val expected = device.created && wanted && preview == null
            assertEquals("$step: pen converges", expected, device.input)
            assertTrue("$step: page changes never shown: $pending", pending.isEmpty() || !device.created)
            assertTrue("$step: left in black and white: $rough", rough.isEmpty() || !device.created)
            assertFalse("$step: dots left", dotted)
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
            fun event(id: Int): String = when (random.nextInt(41)) {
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
                    val faint = random.nextBoolean()
                    val erased = if (random.nextBoolean()) area(random) else null
                    h.erase(a, faint, erased)
                    "erase($a, faint=$faint, erased=$erased)"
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
                29 -> { h.toolbarMoved(); "toolbarMoved" }
                30 -> { h.touch(erasing = true); "touch(erasing)" }
                31, 32 -> { h.near(); "near" }
                33 -> { h.moves(); "moves" }
                34 -> { h.moved(); "moved" }
                35 -> { h.pageReplaced(); "pageReplaced" }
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
            // Scrubbing ends (whichever way), the page stops, the surface works and is there, the
            // collector catches up.
            h.previewOwner?.let { h.endPreview(it) }
            if (h.fast) h.moved()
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
        h.timer.advanceBy(PEN_PAUSE_MS)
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
        // The rest of the stroke never came: nothing may wait for its end.
        h.uiChanged(wanted = true)
        h.timer.advanceBy(PEN_PAUSE_MS)
        h.pageChanged(box)
        assertEquals(box, h.writes.last().area)
    }

    /** Off and on again, it would miss the beginning of a stroke that comes right after the tap. */
    @Test
    fun anotherPenPickedAfterWritingShowsInTheToolbarAndThePenStaysOn() {
        val h = Harness()
        h.open()
        h.stroke(box)
        val writes = h.writes.size
        h.toolChanged() // the harness checks that the pen has it now
        val w = h.writes.drop(writes).single()
        assertTrue("the toolbar gets through", w.force)
        assertEquals("with the ink that only the firmware showed", box, w.area)
        assertTrue("without a break", w.input && h.device.input)
        h.timer.advanceBy(1_000)
        h.stroke(otherBox)
        assertEquals("no post after each stroke", writes + 1, h.writes.size)
    }

    @Test
    fun anotherPenPickedBeforeWritingPostsNothing() {
        val h = Harness()
        h.open()
        val writes = h.writes.size
        h.toolChanged()
        assertTrue(h.device.input)
        assertEquals(writes, h.writes.size)
    }

    /** The firmware takes another area only while it doesn't draw. */
    @Test
    fun theToolbarOpensAndThePenComesBackBesideIt() {
        val h = Harness()
        h.open()
        h.toolbarMoved() // the fake device fails if the area changes with the pen on
        assertTrue("nothing written: at once", h.device.input)
        h.timer.advanceBy(1_000)
        h.stroke(box)
        h.toolbarMoved()
        assertFalse(h.device.input)
        h.assertConverged("after the toolbar")
        h.assertInvariants("after the toolbar")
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

    /** Nobody should write on a page that is not there yet. */
    @Test
    fun aNewPageTurnsThePenOffUntilItIsOnThePanel() {
        val h = Harness()
        h.open()
        h.pageChanged(null)
        assertTrue(h.writes.last().wholePage)
        assertFalse(h.device.input)
        h.timer.advanceBy(PEN_PAUSE_MS - 1)
        h.uiChangedLate() // a message: no reason to wait longer
        assertFalse("off while the post settles", h.device.input)
        h.timer.advanceBy(1)
        assertTrue(h.device.input)
    }

    @Test
    fun anUndoIsShownWithThePenOn() {
        val h = Harness()
        h.open()
        h.pageChanged(box)
        assertTrue("nothing holds the panel", h.writes.last().let { it.area == box && !it.force })
        h.timer.advanceBy(1_000)
        h.stroke(otherBox)
        h.pageChanged(box)
        assertTrue("with the stroke", h.writes.last().let { it.area == box.union(otherBox) && it.force })
        assertTrue("without a break", h.writes.last().input && h.device.input)
    }

    @Test
    fun anUndoIsShownInBlackAndWhiteFirst() {
        val h = Harness()
        h.open()
        h.stroke(box)
        val writes = h.writes.size
        h.pageChanged(box)
        h.timer.advanceBy(FINISH_MS)
        val (first, second) = h.writes.drop(writes)
        assertTrue("at once, through the ink", first.rough && first.force)
        assertEquals("then as it is", box to FINISH_MS, second.area to second.at - first.at)
        assertFalse(second.rough)
    }

    /** On the same spot, say: what is left of the undo must not cost the beginning of a stroke. */
    @Test
    fun writingRightAfterAnUndoIsNotInterrupted() {
        val h = Harness()
        h.open()
        h.pageChanged(box)
        val writes = h.writes.size
        h.timer.advanceBy(FINISH_MS - 1)
        h.stroke(box)
        h.timer.advanceBy(PEN_REST_MS - 1)
        assertEquals("in the middle of a word", writes, h.writes.size)
        h.timer.advanceBy(1)
        assertFalse(h.writes.drop(writes).single().rough)
    }

    /** The menu that opens right after an undo ends the pen, and the wait for the page as it is. */
    @Test
    fun aPageInBlackAndWhiteIsFinishedWhenThePenGoesOff() {
        val h = Harness()
        h.open()
        h.pageChanged(box)
        h.uiChanged(wanted = false)
        assertTrue(h.writes.last().let { it.area == box && !it.rough && !it.input })
    }

    /** Undo, redo, undo, faster than the page can follow as it is. */
    @Test
    fun aSeriesOfUndosIsFinishedOnce() {
        val h = Harness()
        h.open()
        val writes = h.writes.size
        for (area in listOf(box, otherBox, box)) {
            h.pageChanged(area)
            h.timer.advanceBy(FINISH_MS - 1)
        }
        assertTrue("each at once", h.writes.drop(writes).let { w -> w.size == 3 && w.all { it.rough } })
        h.assertConverged("after the series")
        assertEquals("all of it", box.union(otherBox), h.writes.drop(writes + 3).single().area)
    }

    @Test
    fun nothingOfAnEraseComesAfterThePageThatOpensNext() {
        val h = Harness()
        h.open()
        h.erase(box)
        h.pageChanged(null)
        assertTrue(h.writes.last().let { it.wholePage && !it.rough })
        val writes = h.writes.size
        h.assertConverged("on the next page")
        assertEquals(writes, h.writes.size)
    }

    /** Nothing goes but its light dots, which leave no ghost. */
    @Test
    fun anEraserThatHitsNothingIsClearedInOnePost() {
        val h = Harness()
        h.open()
        val writes = h.writes.size
        h.erase(box, erased = null)
        h.assertConverged("after the eraser")
        assertTrue(h.writes.drop(writes).single().let { it.area == box && !it.rough })
    }

    /** An erase leaves the pen its track's colour. */
    @Test
    fun aStrokeRightAfterAnEraseIsDrawnInThePensOwnColour() {
        val h = Harness()
        h.open()
        h.erase(box)
        assertTrue(h.device.input)
        val configured = h.device.timesConfigured
        h.stroke(otherBox) // the harness checks the colour
        assertEquals("not after each stroke", configured, h.device.timesConfigured)
        h.assertConverged("after the stroke")
    }

    /** An undo or another colour tapped with a finger while the pen writes. */
    @Test
    fun whatChangesUnderAStrokeIsShownAfterIt() {
        val h = Harness()
        h.open()
        h.touch()
        val writes = h.writes.size
        h.pageChanged(box)
        h.toolChanged()
        h.timer.advanceBy(1_000)
        assertTrue("the stroke goes on", h.device.input)
        assertEquals(writes, h.writes.size)
        assertEquals("with the tool it began with", h.tool - 1f, h.device.setup?.stroke?.width)
        h.strokeHandled(otherBox)
        h.lift()
        assertEquals(box.union(otherBox), h.writes.drop(writes).single().area)
        h.assertInvariants("after the stroke")
    }

    /** After a scroll, a page turn or a menu. */
    @Test
    fun thePenComesBackAsSoonAsItIsNear() {
        val h = Harness()
        h.open()
        h.uiChanged(wanted = false)
        h.near()
        assertFalse("not over a menu", h.device.input)
        h.timer.advanceBy(1_000)
        h.uiChanged(wanted = true)
        assertFalse("the tap that closed it is no writing", h.device.input)
        h.near()
        assertTrue(h.device.input)
        h.pageChanged(null)
        h.near()
        assertFalse("the new page is on its way", h.device.input)
        h.timer.advanceBy(PICTURE_SAFE_MS)
        assertTrue("before the pause ends", h.device.input)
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

    /** An erased stroke and the eraser's track, a selection and the lasso's: one post, one pause. */
    @Test
    fun changesOfOneTaskAreShownInOnePost() {
        val h = Harness()
        h.open()
        val writes = h.writes.size
        h.touch(erasing = true)
        h.task {
            h.pageChanged(box)
            h.trackHandled(otherBox)
            h.lift()
        }
        assertEquals(box.union(otherBox), h.writes.drop(writes).single().area)
    }

    // --- What can wait ---

    // --- Ghosts ---

    /** Written on right after a scroll. */
    @Test
    fun ghostsFadeOutStepByStepOnceNothingHappens() {
        val h = Harness()
        h.open()
        h.moves()
        h.moved()
        h.timer.advanceBy(PEN_PAUSE_MS)
        h.touch()
        h.timer.advanceBy(2 * FADE_QUIET_MS) // a long stroke
        h.strokeHandled(box)
        h.lift()
        h.timer.advanceBy(FADE_QUIET_MS - 1)
        val writes = h.writes.size
        assertEquals("the ink as it is, before any dots", Triple(box, false, null), h.writes.last().let { Triple(it.area, it.rough, it.dots) })
        h.timer.advanceBy(1)
        assertEquals(0, h.writes.last().dots)
        h.timer.advanceBy(FADE_STEPS * FADE_STEP_MS)
        assertTrue("without a break for the pen", h.device.input)
        h.assertConverged("after the last step")
        val fade = h.writes.drop(writes)
        assertEquals((0 until FADE_STEPS).toList(), fade.mapNotNull { it.dots })
        assertEquals("then without them", listOf(true, false), fade.filter { it.dots == null }.map { it.rough })
    }

    /** The page is clean before the pen touches it, and what has faded already does not start again. */
    @Test
    fun aPenThatComesNearTakesTheDotsOffAndTheRestFadesLater() {
        val h = Harness()
        h.open()
        h.moves()
        h.moved()
        h.timer.advanceBy(FADE_QUIET_MS + 2 * FADE_STEP_MS)
        val writes = h.writes.size
        h.near()
        assertTrue(h.writes.drop(writes).single().let { it.wholePage && it.rough && it.dots == null })
        h.stroke(box)
        h.timer.advanceBy(FADE_QUIET_MS)
        assertEquals("where it stopped", 3, h.writes.last().dots)
    }

    @Test
    fun aPageThatMovesAgainIsNotSlowedDownByWhatWasToFade() {
        val h = Harness()
        h.open()
        h.moves()
        h.moved()
        h.timer.advanceBy(FADE_QUIET_MS)
        val writes = h.writes.size
        h.moves()
        h.pageChanged(null)
        assertTrue(h.writes.drop(writes).let { w -> w.isNotEmpty() && w.none { it.rough || it.dots != null } })
    }

    /** The ink on the last page is the firmware's, and leaves a ghost if one normal picture takes it away. */
    @Test
    fun anotherPageIsShownRoughFirst() {
        val h = Harness()
        h.open()
        h.stroke(box)
        val writes = h.writes.size
        h.pageReplaced()
        h.pageChanged(null)
        h.timer.advanceBy(FINISH_MS)
        assertEquals("what loads meanwhile too", listOf(true, true, false), h.writes.drop(writes).map { it.rough })
        assertTrue(h.writes.drop(writes).all { it.wholePage })
        h.assertConverged("on the next page")
    }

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
        h.strokeHandled(otherBox)
        h.lift()
        h.timer.advanceBy(PEN_REST_MS - 1)
        h.stroke(otherBox)
        h.timer.advanceBy(PEN_REST_MS - 1)
        assertEquals("the pen has not rested", writes, h.writes.size)
        assertTrue(h.device.input)
        h.timer.advanceBy(1)
        assertEquals("with the ink", box.union(otherBox), h.writes.drop(writes).single().area)
        assertTrue(h.device.input)
        h.timer.advanceBy(PEN_PAUSE_MS)
        h.stroke(box)
        h.uiChangedLate()
        h.assertConverged("after a message alone")
    }

    @Test
    fun whatCanWaitIsShownWithWhateverIsShownFirst() {
        val h = Harness()
        h.open()
        h.stroke(box)
        h.pageChangedLate(null)
        h.erase(otherBox)
        assertTrue(h.writes.last().let { it.wholePage && it.force })
        val writes = h.writes.size
        h.assertConverged("after the erase")
        assertTrue("once more, as it is", h.writes.drop(writes).single().wholePage)
    }

    @Test
    fun whatCanWaitDoesNotWaitForAPenThatRests() {
        val h = Harness()
        h.open()
        h.pageChangedLate(box)
        assertEquals(box, h.writes.last().area)
        assertTrue(h.device.input)
    }

    /** The pen misses no stroke, but one that comes too soon loses the picture. */
    @Test
    fun aPictureLostToAnEarlyTouchIsShownOnceThePenHasRested() {
        val h = Harness()
        h.open()
        h.pageChanged(box)
        h.timer.advanceBy(PICTURE_MS - 1)
        val writes = h.writes.size
        h.stroke(otherBox)
        assertEquals("not in the middle of a word", writes, h.writes.size)
        h.timer.advanceBy(PEN_REST_MS)
        assertTrue(h.writes.drop(writes).single().wholePage)
        h.timer.advanceBy(PICTURE_SAFE_MS)
        h.stroke(otherBox)
        h.timer.advanceBy(PEN_REST_MS)
        assertEquals("a later touch loses nothing", writes + 1, h.writes.size)
    }

    /** The toolbar shows by itself on a page not written on, unless the pen comes first. */
    @Test
    fun aToolbarLostToAnEarlyTouchIsShownOnceThePenHasRested() {
        val h = Harness()
        h.open()
        h.timer.advanceBy(1_000)
        h.toolChanged()
        h.timer.advanceBy(FRAME_MS)
        h.stroke(box)
        h.assertConverged("after the stroke")
    }

    /** A menu closes, and the pen is already over the page: it writes before the menu is gone from the panel. */
    @Test
    fun aMenuStillOnThePanelWhenThePenWritesGoesOnceThePenHasRested() {
        val h = Harness()
        h.open()
        h.uiChanged(wanted = false)
        h.timer.advanceBy(1_000)
        h.uiChanged(wanted = true)
        h.near()
        h.timer.advanceBy(FRAME_MS)
        assertTrue("the stroke keeps its beginning", h.device.input)
        h.stroke(box)
        h.assertConverged("after the stroke")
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
        h.erase(box)
        assertFalse("the pen waits for the page", h.device.input)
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
    fun theStrokesOnlyTheFirmwareShowsArePostedOnce() {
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
