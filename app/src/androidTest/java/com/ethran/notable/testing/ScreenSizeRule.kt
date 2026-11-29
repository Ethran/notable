package com.ethran.notable.testing

import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import org.junit.rules.ExternalResource

/**
 * Sets the screen size for a test, and puts the real one back after it. Outside the app the screen
 * size is 0 off an Onyx device, and the device's own on one. With no size given, the test sets it
 * with [set] where it needs one.
 */
class ScreenSizeRule(private val width: Int? = null, private val height: Int? = null) : ExternalResource() {

    private var saved = 0 to 0

    override fun before() {
        saved = SCREEN_WIDTH to SCREEN_HEIGHT
        if (width != null && height != null) set(width, height)
    }

    override fun after() {
        set(saved.first, saved.second)
    }

    /** The screen [width] x [height], as the device held that way. */
    fun set(width: Int, height: Int) {
        SCREEN_WIDTH = width
        SCREEN_HEIGHT = height
    }
}
