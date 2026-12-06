package com.ethran.notable.receiver

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The network a computer joins: [name] is its SSID, [passphrase] its WPA2 password. */
data class DirectCredentials(val name: String, val passphrase: String) {
    // Without the password: this ends up in logs.
    override fun toString() = "DirectCredentials($name)"
}

/** Group status for settings. [PdfReceiver] adds listener readiness and its bind failure. */
sealed interface DirectState {
    data object Off : DirectState
    data object NeedsPermission : DirectState
    data object WifiOff : DirectState
    data object Starting : DirectState

    /** The network is up, and the receiver is not listening on it yet. */
    data class Up(val address: String) : DirectState

    /** The receiver listens on the network's [address]. */
    data class Receiving(val address: String) : DirectState
    data class Failed(val failure: DirectFailure) : DirectState
}

/** Why the Wi-Fi Direct network doesn't work. */
sealed interface DirectFailure {
    data object NoDirect : DirectFailure
    data object ForeignGroup : DirectFailure

    /** Creating the group failed with `WifiP2pManager`'s [reason] code. */
    data class CannotStart(val reason: Int) : DirectFailure
    data object CannotListen : DirectFailure
}

/** A Wi-Fi Direct group Android reports: [address] is ours on it, given when we own it. */
data class SeenGroup(val name: String, val isOwner: Boolean, val address: InetAddress? = null)

/** A failed P2P request, with `WifiP2pManager`'s reason code. */
class P2pException(val reason: Int) : Exception("P2P request failed with reason $reason")

/** The P2P requests [GroupKeeper] makes; each throws [P2pException] when Android refuses it. */
interface P2pRequests {
    /** The group the tablet is in, or null. */
    suspend fun group(): SeenGroup?

    /** Returns once Android has accepted it; the group forms later, and its broadcast tells. */
    suspend fun create(credentials: DirectCredentials)
    suspend fun remove(name: String)
}

/** What the group depends on: a change of any of them starts a new pass. */
data class GroupInputs(
    val wanted: Boolean,
    val permitted: Boolean,
    val credentials: DirectCredentials?,
    val p2pOn: Boolean?,
)

/**
 * Keeps Notable's group as [GroupInputs] ask, through [p2p]. Each new input cancels the pass under
 * way and starts another, which looks at the group and then removes ours, creates ours, or waits.
 * [lookAgain] (Android's connection broadcasts, a receiver start) makes the pass look again. A
 * cancelled pass drops the answers that come late. A failed or unanswered request, or a creation
 * that formed no group, is tried again after a backoff, which a new input resets.
 *
 * Another app's group is left alone until Android reports a change. The last state stays while the
 * pass looks again: a laptop joining sends a broadcast, and must not stop the listener.
 */
class GroupKeeper(private val p2p: P2pRequests, private val log: (String) -> Unit = {}) {
    private val _state = MutableStateFlow<DirectState>(DirectState.Off)
    val state: StateFlow<DirectState> = _state.asStateFlow()

    private val _address = MutableStateFlow<InetAddress?>(null)

    /** Our address on our group while it is up and wanted, for the receiver to listen on. */
    val address: StateFlow<InetAddress?> = _address.asStateFlow()

    private val changes = Channel<Unit>(Channel.CONFLATED)

    suspend fun keep(inputs: Flow<GroupInputs>) = inputs.collectLatest(::pass)

    /** Something may have changed the group: the pass looks at it again. */
    fun lookAgain() {
        changes.trySend(Unit)
    }

    private fun publish(state: DirectState, address: InetAddress? = null) {
        _state.value = state
        _address.value = address
    }

    /** Brings the group in line with [inputs], then keeps it so; runs until new inputs cancel it. */
    private suspend fun pass(inputs: GroupInputs) {
        val wanted = inputs.wanted
        showInputs(inputs)
        // Not known yet: Android says shortly, and that starts another pass.
        if (!inputs.permitted || inputs.p2pOn != true) return
        // Off, and never on: no group of ours to look for.
        val credentials = inputs.credentials ?: return
        var failures = 0
        // The last request was a creation: if the next look finds no group, it failed.
        var created = false
        while (true) {
            try {
                val group = currentGroup()
                val ours = group != null && group.isOwner && group.name == credentials.name
                when {
                    ours && !wanted -> {
                        answer("removeGroup") { p2p.remove(group.name) }
                        awaitChange()
                    }

                    !wanted -> changes.receive()
                    group != null -> {
                        failures = 0
                        created = false
                        showSeen(group, ours)
                        changes.receive()
                    }

                    else -> {
                        if (created) {
                            log("The group didn't form")
                            delay(retryDelay(++failures))
                        }
                        created = true
                        create(credentials)
                        // Its forming, or failing to, sends a broadcast.
                        awaitChange()
                    }
                }
            } catch (_: P2pException) {
                created = false
                delay(retryDelay(++failures))
            } catch (_: TimeoutCancellationException) {
                created = false
                delay(retryDelay(++failures))
            }
        }
    }

    private suspend fun currentGroup(): SeenGroup? = supervisorScope {
        var query: Deferred<SeenGroup?>
        var changed: Boolean
        do {
            // The new query covers changes that were already queued.
            changes.tryReceive()
            query = async { answer("requestGroupInfo") { p2p.group() } }
            val changedDuringQuery = select {
                changes.onReceive { true }
                query.onJoin { false }
            }
            // A change can arrive after the answer wins select, before this coroutine resumes.
            changed = changedDuringQuery || changes.tryReceive().isSuccess
            if (changed) query.cancelAndJoin()
        } while (changed)
        query.await()
    }

    private fun showInputs(inputs: GroupInputs) {
        val shown = _state.value
        when {
            !inputs.wanted -> publish(DirectState.Off)
            !inputs.permitted -> publish(DirectState.NeedsPermission)
            inputs.p2pOn == false -> publish(DirectState.WifiOff)
            shown !is DirectState.Up && shown !is DirectState.Failed -> publish(DirectState.Starting)
        }
    }

    /** A group seen while wanted: ours is up once it has an address, another app's blocks ours. */
    private fun showSeen(group: SeenGroup, ours: Boolean) {
        // Without the address yet, the broadcast that brings it makes the pass look again.
        val address = group.address?.takeIf { ours }
        publish(
            when {
                address != null -> DirectState.Up(address.hostAddress.orEmpty())
                ours -> DirectState.Starting
                else -> DirectState.Failed(DirectFailure.ForeignGroup)
            },
            address
        )
    }

    private suspend fun create(credentials: DirectCredentials) {
        // A failure to create stays shown while it is retried; anything else is old news.
        val shown = _state.value
        if (shown !is DirectState.Failed || shown.failure == DirectFailure.ForeignGroup) publish(DirectState.Starting)
        try {
            answer("createGroup") { p2p.create(credentials) }
        } catch (e: P2pException) {
            // BUSY can mean P2P is still starting. Give it a chance to finish.
            if (e.reason != P2P_BUSY) publish(DirectState.Failed(DirectFailure.CannotStart(e.reason)))
            throw e
        }
    }

    /** [request], given up after [ANSWER_TIMEOUT]: Android sometimes never answers. */
    private suspend fun <T> answer(what: String, request: suspend () -> T): T = try {
        withTimeout(ANSWER_TIMEOUT) { request() }
    } catch (e: TimeoutCancellationException) {
        log("$what got no answer in $ANSWER_TIMEOUT")
        throw e
    }

    private fun retryDelay(failures: Int): Duration = backoff(failures).also { log("Trying again in $it") }

    /** Waits for a change, or until a request's answer would be overdue. */
    private suspend fun awaitChange() {
        withTimeoutOrNull(ANSWER_TIMEOUT) { changes.receive() }
    }

    companion object {
        val ANSWER_TIMEOUT = 10.seconds

        /** `WifiP2pManager.BUSY`, kept here so that this file has no Android imports. */
        private const val P2P_BUSY = 2
    }
}

/** 2 s after the first failure, doubling up to a minute. */
internal fun backoff(failures: Int): Duration =
    (2.seconds * (1 shl (failures.coerceIn(1, 6) - 1))).coerceAtMost(1.minutes)
