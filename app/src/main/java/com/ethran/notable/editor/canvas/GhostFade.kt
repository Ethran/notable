package com.ethran.notable.editor.canvas

import kotlin.math.max

/** In how many steps ghosts fade out. The pattern of [FadeDots] is made for this number. */
internal const val FADE_STEPS = 16

/** How long the dots of one step stay on the page. */
internal const val FADE_STEP_MS = 250L

/** How long nothing must happen before ghosts fade. After a scroll, the pen often comes sooner. */
internal const val FADE_QUIET_MS = 2_000L

/**
 * When the ghosts of a page that has moved fade out. The page is shown [FADE_STEPS] times with dots
 * on it, each time in other places, and then without them ([FadeDots] draws them). Whatever happens
 * meanwhile takes the dots off, and the steps that are left follow later.
 */
internal class GhostFade {
    private var stepsLeft = 0

    /** The dots of a step are on the page. */
    var dotted = false
        private set

    /** The earliest time for the next step. */
    var nextFrom = 0L
        private set

    /** There are steps to show, or dots to take off. */
    val active get() = stepsLeft > 0 || dotted

    /** The step to show next. null: only the dots of the last one are to go. */
    val step get() = if (stepsLeft > 0) FADE_STEPS - stepsLeft else null

    fun start() {
        stepsLeft = FADE_STEPS
    }

    fun stop() {
        stepsLeft = 0
        dotted = false
    }

    /** Something has happened at [now]: the next step waits until it is quiet again. */
    fun putOff(now: Long) {
        nextFrom = now + FADE_QUIET_MS
    }

    /** [picture] has been posted at [now]. */
    fun posted(picture: Picture<*>, now: Long) {
        dotted = picture is Picture.DottedPage
        if (dotted) stepsLeft--
        nextFrom = max(nextFrom, now + FADE_STEP_MS)
    }
}
