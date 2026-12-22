package com.ethran.notable.sync

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncGateTest {

    @Test
    fun `a sync waits while an export holds sync, then runs`() = runTest {
        val gate = SyncGate()
        assertTrue(gate.tryHold())
        val sync = launch { gate.enter() }
        runCurrent()
        assertTrue(sync.isActive)

        gate.release()
        runCurrent()
        assertTrue(sync.isCompleted)
    }

    @Test
    fun `an export waits for a running sync before holding it`() = runTest {
        val gate = SyncGate()
        gate.enter()
        assertFalse(gate.tryHold())
        val hold = launch { gate.hold() }
        runCurrent()
        assertTrue(hold.isActive)

        gate.leave()
        runCurrent()
        assertTrue(hold.isCompleted)
    }
}
