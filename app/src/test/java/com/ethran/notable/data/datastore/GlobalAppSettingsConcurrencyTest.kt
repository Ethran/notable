package com.ethran.notable.data.datastore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Guards against the "Unsupported concurrent change during composition" crash.
 *
 * [GlobalAppSettings.current] is a Compose snapshot state read all over the UI during composition,
 * while [GlobalAppSettings.updateInMemory] is called from background threads. Each update commits
 * inside its own global mutable snapshot, so background writes must be safe against concurrent
 * reads.
 */
class GlobalAppSettingsConcurrencyTest {

    @Test
    fun update_isVisibleAfterCommit() {
        GlobalAppSettings.updateInMemory { AppSettings(version = 1, debugMode = false) }
        GlobalAppSettings.updateInMemory { AppSettings(version = 1, debugMode = true) }

        assertEquals(true, GlobalAppSettings.current.debugMode)
    }

    /**
     * Hammers [GlobalAppSettings.updateInMemory] from many background threads, with no lock of
     * their own, while another thread keeps reading [GlobalAppSettings.current] as composition
     * would. It must complete without throwing.
     */
    @Test
    fun concurrentBackgroundUpdates_doNotThrow() {
        val writers = 8
        val updatesPerWriter = 500
        val pool = Executors.newFixedThreadPool(writers + 1)
        val start = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)

        val readerDone = CountDownLatch(1)
        pool.submit {
            try {
                start.await()
                repeat(writers * updatesPerWriter) {
                    // Plain read, as composition would observe it.
                    GlobalAppSettings.current.version
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            } finally {
                readerDone.countDown()
            }
        }

        val writersDone = CountDownLatch(writers)
        repeat(writers) { writerIndex ->
            pool.submit {
                try {
                    start.await()
                    repeat(updatesPerWriter) { i ->
                        GlobalAppSettings.updateInMemory {
                            AppSettings(version = writerIndex * updatesPerWriter + i)
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    writersDone.countDown()
                }
            }
        }

        start.countDown()
        val finished = writersDone.await(30, TimeUnit.SECONDS) &&
            readerDone.await(30, TimeUnit.SECONDS)
        pool.shutdownNow()

        assertTrue("Writers and reader must finish, not stall", finished)

        assertNull("Concurrent update must not throw", failure.get())
        assertNotNull(GlobalAppSettings.current)
    }
}
