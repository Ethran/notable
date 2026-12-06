package com.ethran.notable.receiver

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Keeping Notable's Wi-Fi Direct group, for the orders of events seen on devices. */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupKeeperTest {
    private val credentials = DirectCredentials("DIRECT-NT-abcd", "passphrase")
    private val address: InetAddress = InetAddress.getByName("192.168.49.1")
    private val ours = SeenGroup(credentials.name, isOwner = true, address)
    private val foreign = SeenGroup("DIRECT-xy-Printer", isOwner = true, address)
    private val up = DirectState.Up("192.168.49.1")

    /** Android's side: the group it reports, and the requests made, in order. */
    private class FakeP2p : P2pRequests {
        var group: SeenGroup? = null
        val calls = mutableListOf<String>()

        /** The reason the next creations fail with, or null to accept them. */
        var createFailure: Int? = null

        /** Requests that are never answered. */
        var silent = false

        /** Overrides the next group lookup so a test can deliver its answer late. */
        var nextGroupAnswer: CompletableDeferred<SeenGroup?>? = null

        override suspend fun group(): SeenGroup? {
            calls += "group"
            if (silent) awaitCancellation()
            val answer = nextGroupAnswer
            nextGroupAnswer = null
            if (answer != null) return answer.await()
            return group
        }

        override suspend fun create(credentials: DirectCredentials) {
            calls += "create"
            createFailure?.let { throw P2pException(it) }
        }

        override suspend fun remove(name: String) {
            calls += "remove $name"
            group = null
        }
    }

    private inner class Keeping(scope: TestScope, inputs: GroupInputs) {
        val p2p = FakeP2p()
        val logged = mutableListOf<String>()
        val keeper = GroupKeeper(p2p) { logged += it }
        val inputs = MutableStateFlow(inputs)

        init {
            scope.backgroundScope.launch { keeper.keep(this@Keeping.inputs) }
            scope.runCurrent()
        }

        /** Android's connection broadcast, with [group] as the group now. */
        fun broadcast(scope: TestScope, group: SeenGroup?) {
            p2p.group = group
            keeper.lookAgain()
            scope.runCurrent()
        }
    }

    private fun TestScope.keeping(wanted: Boolean = true, permitted: Boolean = true, p2pOn: Boolean? = true) =
        Keeping(this, GroupInputs(wanted, permitted, credentials, p2pOn))

    @Test
    fun enabled_waitsForP2p_asks_creates_andIsUpOnceTheGroupForms() = runTest {
        val k = keeping(p2pOn = null)
        assertEquals(DirectState.Starting, k.keeper.state.value)
        assertEquals(emptyList<String>(), k.p2p.calls)

        k.inputs.update { it.copy(p2pOn = true) }
        runCurrent()
        assertEquals(listOf("group", "create"), k.p2p.calls)
        assertEquals(DirectState.Starting, k.keeper.state.value)

        k.broadcast(this, ours)
        assertEquals(up, k.keeper.state.value)
        assertEquals(address, k.keeper.address.value)
    }

    @Test
    fun ourGroupFromAnEarlierRun_isReused() = runTest {
        val k = Keeping(this, GroupInputs(true, true, credentials, p2pOn = null))
        k.p2p.group = ours
        k.inputs.update { it.copy(p2pOn = true) }
        runCurrent()
        assertEquals(listOf("group"), k.p2p.calls)
        assertEquals(up, k.keeper.state.value)
    }

    @Test
    fun settingOff_removesOurGroup_butNotAnotherAppsGroup() = runTest {
        val k = keeping(wanted = false, p2pOn = null)
        k.p2p.group = ours
        k.inputs.update { it.copy(p2pOn = true) }
        runCurrent()
        assertEquals(listOf("group", "remove ${credentials.name}"), k.p2p.calls)
        assertEquals(DirectState.Off, k.keeper.state.value)

        k.broadcast(this, foreign)
        assertEquals(listOf("group", "remove ${credentials.name}", "group"), k.p2p.calls)
    }

    @Test
    fun turnedOffWhileCreating_removesTheGroupThatFormsAfterwards() = runTest {
        val k = keeping()
        assertEquals(listOf("group", "create"), k.p2p.calls)
        k.inputs.update { it.copy(wanted = false) }
        runCurrent()
        assertEquals(DirectState.Off, k.keeper.state.value)

        k.broadcast(this, ours)
        assertEquals("remove ${credentials.name}", k.p2p.calls.last())
        assertNull(k.keeper.address.value)
    }

    @Test
    fun anotherAppsGroup_isLeftAlone_withoutPolling_andOursComesOnceItEnds() = runTest {
        val k = Keeping(this, GroupInputs(true, true, credentials, p2pOn = null))
        k.p2p.group = foreign
        k.inputs.update { it.copy(p2pOn = true) }
        runCurrent()
        assertEquals(DirectState.Failed(DirectFailure.ForeignGroup), k.keeper.state.value)
        advanceTimeBy(10.minutes)
        assertEquals(listOf("group"), k.p2p.calls)

        k.broadcast(this, null)
        assertEquals(listOf("group", "group", "create"), k.p2p.calls)
        assertEquals(DirectState.Starting, k.keeper.state.value)
    }

    @Test
    fun failedCreation_isShown_andRetriedWithBackoff() = runTest {
        val k = Keeping(this, GroupInputs(true, true, credentials, p2pOn = null))
        k.p2p.createFailure = ERROR
        k.inputs.update { it.copy(p2pOn = true) }
        runCurrent()
        assertEquals(DirectState.Failed(DirectFailure.CannotStart(ERROR)), k.keeper.state.value)
        assertEquals(2, k.p2p.calls.size)

        advanceTimeBy(2_001.milliseconds)
        assertEquals(4, k.p2p.calls.size)
        advanceTimeBy(2.seconds)
        assertEquals(4, k.p2p.calls.size)
        advanceTimeBy(2_001.milliseconds)
        assertEquals(6, k.p2p.calls.size)

        // A change starts over: the next failure is retried after 2 s again.
        k.inputs.update { it.copy(p2pOn = false) }
        runCurrent()
        assertEquals(DirectState.WifiOff, k.keeper.state.value)
        k.inputs.update { it.copy(p2pOn = true) }
        runCurrent()
        assertEquals(8, k.p2p.calls.size)
        advanceTimeBy(2_001.milliseconds)
        assertEquals(10, k.p2p.calls.size)
    }

    @Test
    fun busy_isNotShownAsAFailure_andIsRetried() = runTest {
        val k = Keeping(this, GroupInputs(true, true, credentials, p2pOn = null))
        k.p2p.createFailure = BUSY
        k.inputs.update { it.copy(p2pOn = true) }
        runCurrent()
        assertEquals(DirectState.Starting, k.keeper.state.value)
        k.p2p.createFailure = null
        advanceTimeBy(2_001.milliseconds)
        assertEquals(listOf("group", "create", "group", "create"), k.p2p.calls)
    }

    @Test
    fun aGroupThatFailsToForm_isRetriedWithBackoff_despiteItsBroadcasts() = runTest {
        val k = keeping()
        assertEquals(listOf("group", "create"), k.p2p.calls)
        // Accepted, then the forming fails: Android reports no group.
        k.broadcast(this, null)
        assertEquals(listOf("group", "create", "group"), k.p2p.calls)
        advanceTimeBy(2_001.milliseconds)
        assertEquals("create", k.p2p.calls.last())
        k.broadcast(this, null)
        advanceTimeBy(2_001.milliseconds)
        assertEquals(5, k.p2p.calls.size)
        advanceTimeBy(2.seconds)
        assertEquals(6, k.p2p.calls.size)
    }

    @Test
    fun ourGroupEnding_whileP2pStaysOn_dropsTheAddress_andMakesItAgain() = runTest {
        val k = keeping()
        k.broadcast(this, ours)
        assertEquals(up, k.keeper.state.value)
        k.broadcast(this, null)
        assertEquals(DirectState.Starting, k.keeper.state.value)
        assertNull(k.keeper.address.value)
        assertEquals("create", k.p2p.calls.last())
    }

    @Test
    fun aCreationThatNeverForms_isTriedAgain() = runTest {
        val k = keeping()
        assertEquals(listOf("group", "create"), k.p2p.calls)
        advanceTimeBy(GroupKeeper.ANSWER_TIMEOUT + 2_001.milliseconds)
        assertEquals(listOf("group", "create", "group", "create"), k.p2p.calls)
    }

    @Test
    fun aLookThatTimesOut_keepsTheGroupUp_andIsRetried() = runTest {
        val k = keeping()
        k.broadcast(this, ours)
        assertEquals(up, k.keeper.state.value)

        k.p2p.silent = true
        val calls = k.p2p.calls.size
        k.broadcast(this, ours)
        advanceTimeBy(GroupKeeper.ANSWER_TIMEOUT + 1.milliseconds)
        assertEquals(up, k.keeper.state.value)
        assertEquals(address, k.keeper.address.value)
        assertEquals(listOf("requestGroupInfo got no answer in 10s", "Trying again in 2s"), k.logged)

        k.p2p.silent = false
        advanceTimeBy(2_001.milliseconds)
        assertEquals(calls + 2, k.p2p.calls.size)
        assertEquals(up, k.keeper.state.value)
    }

    @Test
    fun aConnectionChange_replacesAnInFlightLookup_withoutDroppingTheAddress() = runTest {
        val k = keeping()
        k.broadcast(this, ours)
        val addresses = mutableListOf<InetAddress?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { k.keeper.address.collect { addresses += it } }

        val staleAnswer = CompletableDeferred<SeenGroup?>()
        k.p2p.nextGroupAnswer = staleAnswer
        val callsBefore = k.p2p.calls.size
        k.broadcast(this, null)
        k.broadcast(this, ours)
        assertEquals(listOf("group", "group"), k.p2p.calls.drop(callsBefore))

        staleAnswer.complete(null)
        runCurrent()
        assertEquals(listOf("group", "group"), k.p2p.calls.drop(callsBefore))
        assertEquals(listOf(address), addresses)
        assertEquals(up, k.keeper.state.value)
    }

    @Test
    fun aLaptopJoining_doesNotDropTheAddress() = runTest {
        val k = keeping()
        k.broadcast(this, ours)
        val addresses = mutableListOf<InetAddress?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { k.keeper.address.collect { addresses += it } }
        k.broadcast(this, ours)
        k.broadcast(this, ours)
        assertFalse(null in addresses)
        assertEquals(up, k.keeper.state.value)
    }

    @Test
    fun p2pOff_dropsTheGroup_andItIsMadeAgainOnceOn() = runTest {
        val k = keeping()
        k.broadcast(this, ours)
        k.inputs.update { it.copy(p2pOn = false) }
        k.p2p.group = null
        runCurrent()
        assertEquals(DirectState.WifiOff, k.keeper.state.value)
        assertNull(k.keeper.address.value)

        k.inputs.update { it.copy(p2pOn = true) }
        runCurrent()
        assertEquals("create", k.p2p.calls.last())
        assertEquals(DirectState.Starting, k.keeper.state.value)
    }

    @Test
    fun withoutPermission_nothingIsAsked() = runTest {
        val k = keeping(permitted = false)
        assertEquals(DirectState.NeedsPermission, k.keeper.state.value)
        assertEquals(emptyList<String>(), k.p2p.calls)
    }

    @Test
    fun backoff_doublesFromTwoSeconds_upToAMinute() {
        assertEquals(listOf(2, 4, 8, 16, 32, 60, 60).map { it.seconds }, (1..7).map(::backoff))
    }

    private companion object {
        const val ERROR = 0 // WifiP2pManager.ERROR
        const val BUSY = 2 // WifiP2pManager.BUSY
    }
}
