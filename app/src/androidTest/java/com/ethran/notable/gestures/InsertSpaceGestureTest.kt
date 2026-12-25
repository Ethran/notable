package com.ethran.notable.gestures

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.testing.waitForCondition
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Touches over the editor while a page cut is open. */
@RunWith(AndroidJUnit4::class)
class InsertSpaceGestureTest {

    @Test(timeout = 60_000)
    fun drag_insertsItsWholeLength_onceTheFingerLifts() {
        val inserted = mutableListOf<Float>()
        val actions = mockk<GestureActions>(relaxed = true) {
            every { isPageCutOpen } returns true
            every { insertSpace(capture(inserted)) } just runs
        }
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var screen: View
            scenario.onActivity { activity ->
                activity.setShowWhenLocked(true)
                activity.setTurnScreenOn(true)
                activity.setContent { EditorGestureReceiver(actions) }
                screen = activity.window.decorView
            }
            assertTrue("on screen", waitForCondition(10_000) { screen.hasWindowFocus() && screen.isLaidOut })

            scenario.onActivity {
                // The drag is recognized with the second step, after 100 dp.
                val step = 60 * screen.resources.displayMetrics.density
                fun drag() {
                    screen.touch(MotionEvent.ACTION_DOWN, 100f)
                    for (i in 1..3) screen.touch(MotionEvent.ACTION_MOVE, 100f + i * step)
                }
                drag()
                screen.touch(MotionEvent.ACTION_CANCEL, 100f + 3 * step)
                drag()
                assertEquals("cancelled, or not finished", emptyList<Float>(), inserted)
                screen.touch(MotionEvent.ACTION_UP, 100f + 3 * step)
                assertEquals(3 * step, inserted.single(), 0.5f)
            }
        }
    }

    private fun View.touch(action: Int, y: Float) {
        val now = SystemClock.uptimeMillis()
        val finger = MotionEvent.PointerProperties().apply { toolType = MotionEvent.TOOL_TYPE_FINGER }
        val place = MotionEvent.PointerCoords().apply { x = 300f; this.y = y; pressure = 1f; size = 1f }
        val event = MotionEvent.obtain(
            now, now, action, 1, arrayOf(finger), arrayOf(place), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        dispatchTouchEvent(event)
        event.recycle()
    }
}
