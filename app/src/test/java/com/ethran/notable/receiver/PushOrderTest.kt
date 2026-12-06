package com.ethran.notable.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PushOrderTest {
    private val order = PushOrder()

    /** The pushes whose file was renamed into place, in order. */
    private val renamed = mutableListOf<Long>()

    private fun replace(name: String, push: Long) = order.replace(name, push) { renamed += push }

    @Test
    fun anEarlierPushThatEndsLater_isNotWritten() {
        val earlier = order.arrive()
        val later = order.arrive()
        assertTrue(replace("a.pdf", later))
        assertFalse(replace("a.pdf", earlier))
        assertEquals(listOf(later), renamed)
    }

    @Test
    fun pushesEndingInOrder_areAllWritten() {
        val pushes = List(3) { order.arrive() }
        for (push in pushes) assertTrue(replace("a.pdf", push))
        assertEquals(pushes, renamed)
    }

    @Test
    fun pushesOfOtherNames_dontCount() {
        val a = order.arrive()
        val b = order.arrive()
        assertTrue(replace("b.pdf", b))
        assertTrue(replace("a.pdf", a))
    }

    @Test
    fun aLaterPushWhoseRenameFailed_doesntStopAnEarlierOne() {
        val earlier = order.arrive()
        val later = order.arrive()
        assertThrows(IOException::class.java) {
            order.replace("a.pdf", later) { throw IOException("No space left on device") }
        }
        assertTrue(replace("a.pdf", earlier))
    }
}
