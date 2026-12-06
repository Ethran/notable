package com.ethran.notable.receiver

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.concurrent.thread

class PushesTest {
    private val pushes = Pushes()

    /** The pushes whose file was renamed into place, in order. */
    private val renamed = mutableListOf<Long>()

    private fun rename(name: String, push: Long) = pushes.renameIfLatest(name, push) { renamed += push }

    @Test
    fun anEarlierPushRenamingLast_isDeclined() {
        val earlier = pushes.next()
        val later = pushes.next()
        assertTrue(rename("a.pdf", later))
        assertFalse(rename("a.pdf", earlier))
        assertEquals(listOf(later), renamed)
    }

    @Test
    fun pushesRenamingInOrder_areAllRenamed() {
        val all = List(3) { pushes.next() }
        for (push in all) assertTrue(rename("a.pdf", push))
        assertEquals(all, renamed)
    }

    @Test
    fun pushesOfOtherNames_dontCount() {
        val a = pushes.next()
        val b = pushes.next()
        assertTrue(rename("b.pdf", b))
        assertTrue(rename("a.pdf", a))
    }

    @Test
    fun aLaterPushWhoseRenameFailed_doesntStopAnEarlierOne() {
        val earlier = pushes.next()
        val later = pushes.next()
        assertThrows(IOException::class.java) {
            pushes.renameIfLatest("a.pdf", later) { throw IOException("No space left on device") }
        }
        assertTrue(rename("a.pdf", earlier))
    }

    @Test
    fun anEarlierPushReplacedBeforeItOpens_doesntOpen() = runBlocking {
        val earlier = pushes.next()
        val later = pushes.next()
        assertTrue(rename("a.pdf", earlier))
        assertTrue(rename("a.pdf", later))
        assertEquals(later, pushes.openIfLatest("a.pdf", later) { later })
        assertNull(pushes.openIfLatest("a.pdf", earlier) { earlier })
    }

    @Test
    fun anOpeningPush_isNoLongerLatest_onceALaterOneRenames() = runBlocking {
        val earlier = pushes.next()
        val later = pushes.next()
        assertTrue(rename("a.pdf", earlier))
        val ran = mutableListOf<String>()
        val results = pushes.openIfLatest("a.pdf", earlier) { ifCurrent ->
            val before = ifCurrent { ran += "before" }
            assertTrue(rename("a.pdf", later))
            before to ifCurrent { ran += "after" }
        }
        assertEquals(true to false, results)
        assertEquals(listOf("before"), ran)
    }

    @Test(timeout = 5000)
    fun aLaterPushRenames_onlyOnceABlockRunIfCurrentHasEnded() = runBlocking {
        val earlier = pushes.next()
        val later = pushes.next()
        assertTrue(rename("a.pdf", earlier))
        lateinit var renaming: Thread
        pushes.openIfLatest("a.pdf", earlier) { ifCurrent ->
            ifCurrent {
                renaming = thread { rename("a.pdf", later) }
                renaming.join(200)
                assertTrue("renamed while the block ran", renaming.isAlive)
            }
        }
        renaming.join()
        assertEquals(listOf(earlier, later), renamed)
    }
}
