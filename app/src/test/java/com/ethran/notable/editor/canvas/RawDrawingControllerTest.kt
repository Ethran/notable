package com.ethran.notable.editor.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The post settle the harness gives the controller. */
private const val SETTLE = 300L

/** What a post needs to the panel, for the tests about it. */
private const val PANEL = 165L

/**
 * The controller's rules, checked at every write and every SDK call against fakes of the panel
 * and the SDK. A random test drives the same events production sends (pen intent, refreshes,
 * erases, previews and their ends, surface teardown, failed writes, late callbacks) in any order;
 * the scenario tests pin the sequences reviews and device tests asked about.
 */
class RawDrawingControllerTest {

    /**
     * Behaves like TouchHelper in onyxsdk-pen 1.5.9 (see [PenDevice]), and fails on the call orders
     * that misbehave on a panel: input on before the pen is configured or over an area the page has
     * moved from, the render on without input (a frozen screen), the pen defaults reset with input on.
     */
    private class FakePenDevice : PenDevice {
        var created = false
        var render = false
        var input = false

        /** The pen style was set after the last [resetPenDefaults]. */
        var armed = false

        /** The drawing area as it is now, and as the SDK was last told. */
        var area = 0
        private var areaSet = -1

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
            if (enabled) assertEquals("input on over an old area", area, areaSet)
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
            areaSet = area
        }

        override fun updateArea() {
            assertFalse("area moved under the pen", input && created)
            areaSet = area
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
        /** How much later each look at the clock shows, for an event that takes time. */
        var millisPerLook = 0L
        override val nowMillis get() = now.also { now += millisPerLook }
        private var seq = 0L
        private val tasks = mutableListOf<Task>()

        override fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit {
            val task = Task(now + delayMillis, seq++, action)
            tasks += task
            return { task.cancelled = true }
        }

        fun advanceBy(millis: Long) = runUntil(now + millis)

        fun advanceUntilIdle() = runUntil(Long.MAX_VALUE)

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
        val rough: List<ScreenArea>,
        val ok: Boolean,
        val input: Boolean,
        val render: Boolean,
    ) {
        val wholePage get() = preview == null && area == null
        val force get() = rough.isNotEmpty()
    }

    /** [panelMillis]: how long a post needs to the panel. 0: at once, for the tests of other rules. */
    private class Harness(panelMillis: Long = 0) {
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

        /** The page that is up, and how it looks: another number after every change. */
        private var page = 0L
        private var look = 0

        /** The page has loaded. As in DrawCanvas, the pen is wanted only once it was posted like that. */
        var loaded = true
        private var loadedPagePosted: Long? = null
        private val drawingWanted get() = wanted && loaded && loadedPagePosted == page

        /** The [page] last posted (null: a preview, or nothing yet), and when it gets to the panel. */
        private var posted: Long? = null
        private var onPanelAt = 0L

        /** The [page] that was up when the pen came on. */
        private var penPage = 0L

        /**
         * When the page was last written under the pen while it was still wanted: the pen was
         * turned off for that write, and must stay off for the settle.
         */
        private var refreshOffAt: Long? = null

        val controller = RawDrawingController<String>(
            pen = device,
            drawingWanted = { drawingWanted },
            configurePen = { device.armed = true },
            postToSurface = { area, preview, rough ->
                val force = rough.isNotEmpty()
                writes += Write(timer.now, area, preview, rough, surfaceValid, device.input, device.render)
                assertTrue("write without a session", device.created)
                if (preview == null) {
                    assertEquals("page written over a preview", null, this.preview)
                } else {
                    assertEquals("a preview not asked for", this.preview, preview)
                }
                if (!force) assertFalse("plain post under the firmware render", device.render)
                if (force) assertFalse("forced push with input on", device.input)
                if (preview == null && !force && device.input && drawingWanted) refreshOffAt = timer.now
                if (preview == null && device.input) assertEquals("another page posted under the pen", penPage, page)
                if (surfaceValid && preview != null) posted = null
                if (surfaceValid && preview == null && area == null) {
                    if (posted != page) onPanelAt = timer.now + panelMillis
                    posted = page
                    if (loaded) loadedPagePosted = page
                }
                // A rough picture is not the page yet.
                if (surfaceValid && preview == null && !force) pending.removeAll { covers(area, it) }
                surfaceValid
            },
            pagePicture = { PagePicture(page, look to loaded) },
            timer = timer,
            postSettleMillis = { SETTLE },
            eraseSettleMillis = { if (it) 500L else 150L },
            panelMillis = panelMillis,
            checkThread = {},
            log = {},
        )

        init {
            device.beforeInputChange = { on ->
                if (on) {
                    refreshOffAt?.let {
                        assertTrue("pen back ${timer.now - it} ms after a refresh", timer.now - it >= SETTLE)
                    }
                    refreshOffAt = null
                    assertTrue("pen on while the page is on its way to the panel", timer.now >= onPanelAt)
                    penPage = page
                }
            }
        }

        // The events production sends, each noting the page change it makes.

        fun rebuildSession() {
            posted = null
            pending += null
            controller.rebuildSession()
        }

        fun closeSession() = controller.closeSession()

        fun drawingConditionsChanged() {
            pending += null
            controller.drawingConditionsChanged()
        }

        /** A pan or zoom moves the page. */
        var moving = false
            private set

        fun pageMoving(moving: Boolean) {
            this.moving = moving
            if (moving) device.area++ else pending += null
            controller.pageMoving(moving)
        }

        fun showPage(area: ScreenArea?) {
            look++
            pending += area
            controller.showPage(area)
        }

        fun showPageIfChanged(changed: Boolean) {
            if (changed) {
                look++
                pending += null
            }
            controller.showPageIfChanged()
        }

        /** Another page is up, [loaded] already if it was still in memory. */
        fun turnPage(loaded: Boolean) {
            page++
            this.loaded = loaded
            showPageIfChanged(changed = true)
        }

        /** The page that is up has loaded, which changed its look if it was [redrawn]. */
        fun pageLoaded(redrawn: Boolean) {
            loaded = true
            showPageIfChanged(redrawn)
        }

        fun commitErase(area: ScreenArea, byPen: Boolean) {
            look++
            pending += area
            controller.commitErase(area, byPen)
        }

        /** A stroke handled; the firmware shows it if the pen is still on, else the app does. */
        fun strokeDrawn(area: ScreenArea) {
            look++
            if (!controller.firmwareInkEnabled) pending += area
            controller.strokeDrawn(area)
        }

        /** The QuickNav scrub under way (or the last one). */
        var scrub = 1

        /** Who showed [preview]. */
        var previewOwner: Int? = null

        fun showPreview(token: String, scrub: Int = this.scrub) {
            preview = token
            previewOwner = scrub
            controller.showPreview(scrub, "page-$token", token)
        }

        /** [scrub] ended; its preview, or an earlier scrub's, ends if it still owns the surface. */
        fun endPreview(scrub: Int = this.scrub) {
            val owner = previewOwner
            val ends = preview != null && owner != null && owner <= scrub
            if (!ends) {
                assertFalse("ended someone else's preview", controller.endPreview(scrub))
                return
            }
            preview = null
            previewOwner = null
            pending += null
            assertTrue(controller.endPreview(scrub))
        }

        fun pageWrites() = writes.filter { it.preview == null }

        /** Holds after every event. */
        fun assertInvariants(step: String) {
            assertEquals("$step: input and render together", device.input, device.render)
            assertEquals("$step: record matches the device", device.input, controller.firmwareInkEnabled)
            assertTrue("$step: enabled without the pen style", !device.input || device.armed)
            assertEquals("$step: a touch is for the page the pen came on for", penPage, controller.penShowing)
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
            val h = Harness(PANEL)
            h.rebuildSession()
            // The collector reports a change one dispatch later; other work can run in between.
            var conditionsChangePending = false
            val trace = mutableListOf<String>()
            repeat(60) {
                val op = when (random.nextInt(44)) {
                    in 0..5 -> {
                        h.wanted = !h.wanted
                        conditionsChangePending = true
                        "wanted=${h.wanted}"
                    }
                    in 6..9 -> {
                        val a = if (random.nextBoolean()) null else area(random)
                        h.showPage(a)
                        "showPage($a)"
                    }
                    in 10..12 -> {
                        val a = area(random)
                        val byPen = random.nextBoolean()
                        h.commitErase(a, byPen)
                        "commitErase($a, $byPen)"
                    }
                    22, 23 -> {
                        // Also a late one, handled after the pen went off.
                        val a = area(random)
                        h.strokeDrawn(a)
                        "strokeDrawn($a)"
                    }
                    13, 14 -> { h.rebuildSession(); "rebuildSession" }
                    15 -> { h.closeSession(); "closeSession" }
                    16, 17 -> {
                        h.surfaceValid = !h.surfaceValid
                        "surfaceValid=${h.surfaceValid}"
                    }
                    18, 19 -> {
                        // A new scrub, often before the end of the last one is handled.
                        h.scrub++
                        val token = "preview$it"
                        h.showPreview(token)
                        "showPreview(${h.scrub}, $token)"
                    }
                    20 -> { h.endPreview(); "endPreview(${h.scrub})" }
                    21 -> { h.endPreview(h.scrub - 1); "late endPreview(${h.scrub - 1})" }
                    36, 37 -> {
                        // A pan or zoom starts, or settles (each event is ordered, sent once).
                        h.pageMoving(!h.moving)
                        "pageMoving(${h.moving})"
                    }
                    in 38..41 -> {
                        // Loaded before, the page is just asked for again.
                        val redrawn = random.nextBoolean()
                        h.pageLoaded(redrawn)
                        "pageLoaded($redrawn)"
                    }
                    42, 43 -> {
                        val loaded = random.nextBoolean()
                        h.turnPage(loaded)
                        "turnPage($loaded)"
                    }
                    else -> {
                        val ms = random.nextLong(0, 800)
                        h.timer.advanceBy(ms)
                        "advance($ms)"
                    }
                }
                if (conditionsChangePending && random.nextInt(3) != 0) {
                    h.drawingConditionsChanged()
                    conditionsChangePending = false
                }
                trace += op
                h.assertInvariants("seed $seed, after ${trace.joinToString()}")
            }
            // Scrubbing ends (whichever way), the surface works and is there, the collector catches up.
            h.previewOwner?.let { h.endPreview(it) }
            if (h.moving) h.pageMoving(false)
            h.surfaceValid = true
            if (!h.device.created) h.rebuildSession()
            if (conditionsChangePending) h.drawingConditionsChanged()
            h.pageLoaded(redrawn = false)
            h.showPage(ScreenArea(0, 0, 1, 1)) // any later event writes what failed before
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
        assertTrue("posted while the firmware still read the pen", w.input)
        assertFalse("with its render frozen", w.render)
        assertFalse(h.device.input)
    }

    @Test
    fun closingAPopupBringsThePenBackAtOnce() {
        val h = Harness(PANEL)
        h.rebuildSession()
        h.wanted = false // a popup opens
        h.drawingConditionsChanged()
        h.timer.advanceBy(1_000)
        h.wanted = true // and closes
        h.drawingConditionsChanged()
        assertTrue("the page is shown first", h.writes.last().wholePage)
        assertTrue("and the pen is back with no wait", h.device.input)
    }

    /** The pen is off while a pan or zoom moves the page; the settled page reaches the panel before it comes back. */
    @Test
    fun aSettledPageIsPostedOnceAndThePenComesBackWhenItHasSettled() {
        val h = Harness()
        h.rebuildSession()
        h.pageMoving(true)
        assertFalse("off while the page moves", h.device.input)
        h.timer.advanceBy(1_000)
        h.showPage(null) // a step of the gesture
        assertFalse(h.device.input)
        val writes = h.writes.size
        h.pageMoving(false)
        assertEquals("the settled page, posted once", writes + 1, h.writes.size)
        assertTrue(h.writes.last().wholePage)
        h.timer.advanceBy(SETTLE - 1)
        assertFalse("off while the post settles", h.device.input)
        h.timer.advanceBy(1)
        assertTrue(h.device.input)
        assertEquals("no other post", writes + 1, h.writes.size)
    }

    /** Settled under a popup: posted then; the popup closing brings the pen back at once. */
    @Test
    fun aPageSettledUnderAPopupIsPostedThenAndThePopupsCloseIsNotDelayed() {
        val h = Harness()
        h.rebuildSession()
        h.pageMoving(true)
        h.wanted = false // a popup opens
        h.drawingConditionsChanged()
        h.pageMoving(false)
        assertTrue("the settled page is posted", h.writes.last().wholePage)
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
        assertTrue(h.device.input)
        assertTrue(h.device.armed)
    }

    // --- Refreshes while the pen draws ---

    @Test
    fun aRefreshTurnsThePenOffUntilThePostHasSettled() {
        val h = Harness()
        h.rebuildSession()
        h.showPage(box) // a scroll, the line tool, a selection
        val w = h.writes.last()
        assertTrue("the whole page: the firmware layer is dropped", w.wholePage)
        assertFalse(h.device.input)
        h.timer.advanceBy(SETTLE - 1)
        assertFalse("off while the post settles", h.device.input)
        h.timer.advanceBy(1)
        assertTrue(h.device.input)
    }

    /** A page turned to is asked for twice: when it is shown, and once it has loaded. */
    @Test
    fun thePageOnThePanelIsNotPostedAgain() {
        val h = Harness()
        h.rebuildSession()
        h.showPageIfChanged(changed = false)
        assertEquals("only the session's post", 1, h.writes.size)
        assertTrue("the pen stays on", h.device.input)
        h.showPageIfChanged(changed = true)
        assertTrue(h.writes.last().wholePage)
        assertFalse("off for the post", h.device.input)
    }

    /** After writing, the panel takes only ink until the pen is off: posted before, the page would be lost. */
    @Test
    fun anotherPageIsPostedOnceThePenIsOffAndThePenWaitsUntilItShows() {
        val h = Harness(PANEL)
        h.rebuildSession()
        h.timer.advanceBy(PANEL)
        h.strokeDrawn(box)
        h.turnPage(loaded = true)
        assertFalse(h.writes.last().input)
        h.timer.advanceBy(PANEL - 1)
        h.pageLoaded(redrawn = false)
        assertFalse("a touch now would lose the page", h.device.input)
        h.timer.advanceBy(1)
        assertTrue("and no longer", h.device.input)
        assertEquals("posted once", 2, h.writes.size)
    }

    /** What the load has drawn is posted too, but the pen doesn't wait for that. */
    @Test
    fun thePenWaitsForTheFirstPostOfAPageOnly() {
        val h = Harness(PANEL)
        h.loaded = false
        h.rebuildSession()
        h.timer.advanceBy(PANEL - 1)
        h.pageLoaded(redrawn = true)
        assertFalse(h.device.input)
        h.timer.advanceBy(1)
        assertTrue(h.device.input)
    }

    @Test
    fun aHoldEndingWhileAnEventIsHandledStillBringsThePenBack() {
        for (left in 1L..10L) {
            val h = Harness(PANEL)
            h.rebuildSession()
            h.timer.advanceBy(PANEL - left)
            h.timer.millisPerLook = 1
            h.drawingConditionsChanged()
            h.timer.millisPerLook = 0
            h.timer.advanceUntilIdle()
            assertTrue("$left ms before the end", h.device.input)
        }
    }

    @Test
    fun refreshesDuringTheHoldExtendIt() {
        val h = Harness()
        h.rebuildSession()
        h.showPage(null) // a scroll starts
        h.timer.advanceBy(200)
        h.showPage(null) // and goes on
        h.timer.advanceBy(SETTLE - 1)
        assertFalse(h.device.input)
        h.timer.advanceBy(1)
        assertTrue(h.device.input)
    }

    @Test
    fun theEndOfAHoldFollowsTheLatestIntent() {
        val h = Harness()
        h.rebuildSession()
        h.showPage(null) // the pen is held off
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
        h.showPage(box)
        h.timer.advanceBy(SETTLE) // the hold ends; the write fails again
        assertFalse("the pen waits for the page", h.device.input)
        h.surfaceValid = true
        h.timer.advanceBy(500) // no editor event: the recovery wake
        assertTrue(h.pageWrites().last().let { it.ok && it.wholePage })
        h.timer.advanceUntilIdle()
        h.assertConverged("after the recovery")
    }

    @Test
    fun aFailedRefreshIsWrittenByTheNextEvent() {
        val h = Harness()
        h.rebuildSession()
        h.surfaceValid = false
        h.showPage(box)
        h.surfaceValid = true
        h.showPage(otherBox) // before the recovery wake
        assertTrue(h.pageWrites().last().let { it.ok && it.wholePage })
        h.timer.advanceUntilIdle()
        h.assertConverged("after the next event")
    }

    @Test
    fun aPostAfterAFailedRefreshSettlesBeforeThePenComesBack() {
        val h = Harness()
        h.rebuildSession()
        h.surfaceValid = false
        h.showPage(box) // the pen goes off; the post fails
        h.surfaceValid = true
        h.timer.advanceBy(SETTLE) // the hold ends; the retry succeeds
        assertTrue(h.pageWrites().last().let { it.ok && it.at == SETTLE })
        assertFalse("not back on the tick of the post", h.device.input)
        h.timer.advanceBy(SETTLE - 1)
        assertFalse("off while that post settles", h.device.input)
        h.timer.advanceBy(1)
        assertTrue(h.device.input)
    }

    // --- Erase ---

    /** The pen is back 200 ms after the second picture, or when the settle of the erase ends. */
    @Test
    fun anEraseIsShownRoughlyAndThenAsItIsBeforeThePenComesBack() {
        for ([byPen, penBackAt] in listOf(false to 350L, true to 500L)) {
            val h = Harness()
            h.rebuildSession()
            val writes = h.writes.size
            h.commitErase(box, byPen)
            h.timer.advanceBy(penBackAt - 1)
            assertFalse("off until $penBackAt ms", h.device.input)
            h.timer.advanceBy(1)
            assertTrue("on at $penBackAt ms", h.device.input)
            val [rough, finished] = h.writes.drop(writes).also { assertEquals(2, it.size) }
            assertEquals(listOf(0L, 150L), listOf(rough.at, finished.at))
            assertEquals(listOf(box, box), listOf(rough.area, finished.area))
            assertEquals(listOf(box), rough.rough)
            assertFalse(finished.force)
        }
    }

    @Test
    fun aRefreshRightAfterAnEraseWaitsForItsSecondPicture() {
        val h = Harness()
        h.rebuildSession()
        h.commitErase(box, byPen = false)
        h.showPage(otherBox)
        assertTrue("only the rough picture so far", h.writes.last().force)
        h.timer.advanceBy(150)
        assertEquals(box.union(otherBox), h.writes.last().area)
        assertTrue(h.pending.isEmpty())
    }

    /** The second picture comes due while a refresh just before it is being handled. */
    @Test
    fun aRefreshJustBeforeTheSecondPictureDoesNotLoseIt() {
        val h = Harness()
        h.rebuildSession()
        h.commitErase(box, byPen = false)
        h.timer.advanceBy(149)
        h.timer.millisPerLook = 1
        h.showPage(otherBox)
        h.timer.millisPerLook = 0
        h.timer.advanceUntilIdle()
        assertTrue("shown as it is", h.pending.isEmpty())
        assertTrue("the pen is back", h.device.input)
    }

    @Test
    fun aFailedErasePushIsWrittenWhenTheSettleEnds() {
        val h = Harness()
        h.rebuildSession()
        h.surfaceValid = false
        h.commitErase(box, byPen = false)
        h.surfaceValid = true
        h.timer.advanceBy(150)
        assertEquals(box, h.pageWrites().last().area)
        assertTrue(h.pageWrites().last().ok)
        h.timer.advanceUntilIdle()
        h.assertConverged("after the failed erase")
    }

    @Test
    fun aPostAfterAFailedErasePushSettlesBeforeThePenComesBack() {
        val h = Harness()
        h.rebuildSession()
        h.surfaceValid = false
        h.commitErase(box, byPen = false) // the forced push fails
        h.surfaceValid = true
        h.timer.advanceBy(150) // the erase settle ends; the plain post succeeds
        assertTrue(h.pageWrites().last().let { it.ok && it.at == 150L })
        assertFalse("not back on the tick of the post", h.device.input)
        h.timer.advanceBy(SETTLE - 1)
        assertFalse("off while that post settles", h.device.input)
        h.timer.advanceBy(1)
        assertTrue(h.device.input)
    }

    @Test
    fun aFailedErasePushIsWrittenByTheNextEventWhileThePenStaysOff() {
        val h = Harness()
        h.rebuildSession()
        h.surfaceValid = false
        h.commitErase(box, byPen = false)
        h.surfaceValid = true
        h.wanted = false // a popup opens during the settle
        h.drawingConditionsChanged()
        h.timer.advanceUntilIdle()
        assertTrue("shown with the pen off", h.pending.isEmpty())
        assertFalse(h.device.input)
    }

    // --- Strokes only the firmware shows ---

    @Test
    fun anEraseCommitAlsoPushesTheStrokesOnlyTheFirmwareShows() {
        val h = Harness()
        h.rebuildSession()
        h.strokeDrawn(otherBox)
        h.commitErase(box, byPen = false)
        assertEquals(box.union(otherBox), h.writes.last().area)
        assertEquals("greys between the two stay", listOf(otherBox, box), h.writes.last().rough)
    }

    @Test
    fun droppingTheFirmwareLayerForgetsItsStrokes() {
        val h = Harness()
        h.rebuildSession()
        h.strokeDrawn(otherBox)
        h.showPage(null) // the pen goes off: the page is posted with the stroke, the layer dropped
        h.timer.advanceUntilIdle()
        h.commitErase(box, byPen = false)
        assertEquals("only the erased area", box, h.writes.last().area)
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
        h.commitErase(box, byPen = false) // a late erase
        h.showPage(null) // a background redraw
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
        h.showPage(null) // the chosen page is switched in and redrawn before the scrub's end lands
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
        h.showPage(box) // the next event
        assertTrue("the whole page, not just box", h.pageWrites().last().let { it.ok && it.wholePage })
        assertFalse("a post after a failure settles first", h.device.input)
        h.timer.advanceBy(SETTLE - 1)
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
        h.showPage(box) // fails, and so do all its recovery wakes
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
        h.showPage(box) // fails, and so do all its recovery wakes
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
