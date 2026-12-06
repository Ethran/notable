package com.ethran.notable.receiver

import java.net.InetAddress

/** The network a computer joins: [name] is its SSID, [passphrase] its WPA2 password. */
data class DirectCredentials(val name: String, val passphrase: String) {
    // Without the password: this ends up in logs.
    override fun toString() = "DirectCredentials($name)"
}

/** What the Wi-Fi Direct side of the receiver is doing, for the settings screen. */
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

/** Why the Wi-Fi Direct network doesn't work; the settings show each in the user's language. */
sealed interface DirectFailure {
    data object NoDirect : DirectFailure
    data object ForeignGroup : DirectFailure
    data class CannotStart(val error: P2pError) : DirectFailure
    data object CannotListen : DirectFailure
}

/** A failed P2P request, after `WifiP2pManager`'s reason codes. */
enum class P2pError { BUSY, ERROR, UNSUPPORTED, OTHER }

/** A Wi-Fi Direct group Android reports: [address] is ours on it, given when we own it. */
data class SeenGroup(val name: String, val isOwner: Boolean, val address: InetAddress? = null)

/** What is known about the group the tablet is in. */
sealed interface GroupView {
    /** Not asked yet, or something happened that may have changed it. */
    data object Unknown : GroupView
    data object None : GroupView
    data class Seen(val group: SeenGroup) : GroupView
}

/** A P2P request under way. Its answer carries [id]; an answer with another id is stale. */
data class GroupOp(val id: Long, val kind: Kind, val name: String? = null) {
    enum class Kind { QUERY, CREATE, REMOVE }
}

/** Something [decideGroup] reacts to: a change asked for, or an answer from Android. */
sealed interface GroupEvent {
    /** The setting, the permission and the credentials, whenever the receiver starts or they change. */
    data class Settings(
        val wanted: Boolean,
        val permitted: Boolean,
        val credentials: DirectCredentials?,
    ) : GroupEvent

    /** New credentials: the group named [old] goes, and one with the new name comes. */
    data class Renewed(val old: DirectCredentials?, val credentials: DirectCredentials) : GroupEvent
    data class P2p(val on: Boolean) : GroupEvent

    /** Android's broadcast: [group] is the group formed, null for none. */
    data class Connection(val group: SeenGroup?) : GroupEvent
    data class Answer(val opId: Long, val group: SeenGroup?) : GroupEvent
    data class Done(val opId: Long) : GroupEvent
    data class Failed(val opId: Long, val error: P2pError) : GroupEvent
    data class TimedOut(val opId: Long) : GroupEvent
    data object RetryDue : GroupEvent
}

/** What [decideGroup] asks the Android side to do. Every request ends in an event with its op id. */
sealed interface GroupAction {
    data class Query(val opId: Long) : GroupAction
    data class Create(val opId: Long, val credentials: DirectCredentials, val anyBand: Boolean) : GroupAction
    data class Remove(val opId: Long, val name: String) : GroupAction

    /** Send [GroupEvent.RetryDue] after [millis], replacing a retry already waiting. */
    data class RetryIn(val millis: Long) : GroupAction
}

/**
 * Everything the decisions about Notable's group depend on.
 *
 * @property wanted the setting is on (the receiver also starts with it off, to remove a group left over).
 * @property retired names of our groups from before the password was renewed: removed when seen,
 *   and kept, as Android may still report a group for a moment after removing it.
 * @property p2pOn null until Android has said.
 * @property recheck asked about again when nothing else is under way, without forgetting what is
 *   known: Notable may have missed broadcasts while in the background.
 * @property op the request under way; nothing else is asked until it is answered or times out.
 * @property anyBand a creation on 5 GHz failed with ERROR, so any band is taken.
 * @property failure the last creation's failure, shown until something changes.
 * @property failures consecutive failed or unanswered requests, for the backoff.
 * @property waiting a retry is due after a failure; nothing is asked until then.
 */
data class GroupModel(
    val wanted: Boolean = false,
    val permitted: Boolean = false,
    val credentials: DirectCredentials? = null,
    val retired: Set<String> = emptySet(),
    val p2pOn: Boolean? = null,
    val group: GroupView = GroupView.Unknown,
    val recheck: Boolean = false,
    val op: GroupOp? = null,
    val lastOpId: Long = 0,
    val anyBand: Boolean = false,
    val failure: DirectFailure? = null,
    val failures: Int = 0,
    val waiting: Boolean = false,
) {
    /** Ours, by its name: the current one or a retired one. Only a group we own is ours. */
    fun isOurs(group: SeenGroup) = group.isOwner &&
            (group.name == credentials?.name || group.name in retired)

    private fun isCurrent(group: SeenGroup) = group.isOwner && group.name == credentials?.name &&
            group.name !in retired

    /** Our group's address while it is up and wanted, for the receiver to listen on. */
    val address: InetAddress?
        get() = (group as? GroupView.Seen)?.group
            ?.takeIf { wanted && permitted && isCurrent(it) }?.address

    val state: DirectState
        get() {
            val seen = (group as? GroupView.Seen)?.group
            val address = address
            return when {
                !wanted -> DirectState.Off
                !permitted -> DirectState.NeedsPermission
                p2pOn == false -> DirectState.WifiOff
                address != null -> DirectState.Up(address.hostAddress.orEmpty())
                seen != null && !isOurs(seen) -> DirectState.Failed(DirectFailure.ForeignGroup)
                else -> failure?.let { DirectState.Failed(it) } ?: DirectState.Starting
            }
        }
}

/**
 * The next model after [event], and what to ask Android for. Pure, so that every order of events
 * can be tested on the JVM.
 *
 * In short: while P2P is on, an unknown group is asked about, a missing group is made if wanted,
 * and our group is removed if not wanted or retired; another app's group is left alone until
 * Android reports it gone. One request at a time; a failed or unanswered one is retried after a
 * backoff that a change of the setting or of P2P resets.
 */
fun decideGroup(model: GroupModel, event: GroupEvent): Pair<GroupModel, List<GroupAction>> {
    val m = model
    fun isAnswer(opId: Long) = m.op?.id == opId
    val next = when (event) {
        is GroupEvent.Settings -> {
            val changed = event.wanted != m.wanted || event.permitted != m.permitted
            m.copy(
                wanted = event.wanted,
                permitted = event.permitted,
                // Read before a renewal, they may arrive after it: retired names don't come back.
                credentials = event.credentials?.takeIf { it.name !in m.retired } ?: m.credentials,
                recheck = true,
            ).let { if (changed) it.resetBackoff() else it }
        }

        is GroupEvent.Renewed -> m.copy(
            credentials = event.credentials,
            retired = m.retired + listOfNotNull(event.old?.name, m.credentials?.name) - event.credentials.name,
        )

        is GroupEvent.P2p -> when {
            event.on == m.p2pOn -> m
            // Sleep or Wi-Fi off: the group is gone, and nothing asked for comes back.
            !event.on -> m.copy(p2pOn = false, group = GroupView.None, op = null).resetBackoff()
            else -> m.copy(p2pOn = true, group = GroupView.Unknown).resetBackoff()
        }

        is GroupEvent.Connection -> {
            val formed = event.group
            val op = m.op
            val answered = when (op?.kind) {
                // The query's own answer, coming later, may be older than this.
                GroupOp.Kind.QUERY -> true
                // A creation is answered by its group forming, not by its callback; not by another
                // group, such as a retired one Android still reports.
                GroupOp.Kind.CREATE -> formed != null && formed.isOwner && formed.name == op.name
                else -> false
            }
            m.copy(
                group = formed?.let { GroupView.Seen(it) } ?: GroupView.None,
                op = if (answered) null else op,
                recheck = if (answered && op?.kind == GroupOp.Kind.QUERY) false else m.recheck,
            ).let { if (formed != null && m.isOurs(formed)) it.copy(failures = 0, failure = null) else it }
        }

        is GroupEvent.Answer -> if (!isAnswer(event.opId)) return m to emptyList()
        else m.copy(op = null, recheck = false, group = event.group?.let { GroupView.Seen(it) } ?: GroupView.None)

        // Gone, without asking: Android may still report it for a moment. A broadcast corrects it.
        is GroupEvent.Done -> if (!isAnswer(event.opId)) return m to emptyList()
        else m.copy(op = null, group = GroupView.None)

        is GroupEvent.Failed -> if (!isAnswer(event.opId)) return m to emptyList()
        else {
            val creating = m.op?.kind == GroupOp.Kind.CREATE
            return m.failed().let { failed ->
                failed.copy(
                    anyBand = m.anyBand || creating && event.error == P2pError.ERROR,
                    // BUSY: P2P is still starting, and ENABLED comes next. Retried anyway, in case.
                    failure = if (creating && event.error != P2pError.BUSY)
                        DirectFailure.CannotStart(event.error) else m.failure,
                ) to listOf(GroupAction.RetryIn(backoffMillis(failed.failures)))
            }
        }

        is GroupEvent.TimedOut -> if (!isAnswer(event.opId)) return m to emptyList()
        else return m.failed().let { it to listOf(GroupAction.RetryIn(backoffMillis(it.failures))) }

        GroupEvent.RetryDue -> m.copy(waiting = false)
    }
    return step(next)
}

/** The request to make now, if any. */
private fun step(m: GroupModel): Pair<GroupModel, List<GroupAction>> {
    if (!m.permitted || m.p2pOn != true || m.op != null || m.waiting) return m to emptyList()
    val id = m.lastOpId + 1
    fun start(kind: GroupOp.Kind, name: String? = null, action: GroupAction) =
        m.copy(op = GroupOp(id, kind, name), lastOpId = id) to listOf(action)
    val group = m.group
    if (group is GroupView.Seen && m.isOurs(group.group) && (!m.wanted || group.group.name in m.retired)) {
        val name = group.group.name
        return start(GroupOp.Kind.REMOVE, name, GroupAction.Remove(id, name))
    }
    if (group == GroupView.Unknown || m.recheck) return start(GroupOp.Kind.QUERY, action = GroupAction.Query(id))
    return when (group) {
        GroupView.Unknown -> m to emptyList()
        GroupView.None -> {
            val credentials = m.credentials
            if (!m.wanted || credentials == null) m to emptyList()
            else start(GroupOp.Kind.CREATE, credentials.name, GroupAction.Create(id, credentials, m.anyBand))
        }

        // Up, or another app's: nothing to do until Android reports a change.
        is GroupView.Seen -> m to emptyList()
    }
}

private fun GroupModel.resetBackoff() = copy(failures = 0, waiting = false, failure = null)

/**
 * No request under way, a retry due, and the group to be asked about again. A failed query keeps
 * what was known, so that a recheck that times out doesn't stop the listener on a group still up;
 * it stays to be rechecked.
 */
private fun GroupModel.failed() = copy(
    op = null,
    group = if (op?.kind == GroupOp.Kind.QUERY) group else GroupView.Unknown,
    failures = failures + 1,
    waiting = true,
)

private const val FIRST_RETRY_MILLIS = 2_000L
private const val MAX_RETRY_MILLIS = 60_000L

/** 2 s after the first failure, doubling up to a minute. */
internal fun backoffMillis(failures: Int): Long =
    (FIRST_RETRY_MILLIS shl (failures.coerceIn(1, 6) - 1)).coerceAtMost(MAX_RETRY_MILLIS)
