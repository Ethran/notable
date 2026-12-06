package com.ethran.notable.receiver

import com.ethran.notable.receiver.GroupAction.Create
import com.ethran.notable.receiver.GroupAction.Query
import com.ethran.notable.receiver.GroupAction.Remove
import com.ethran.notable.receiver.GroupAction.RetryIn
import com.ethran.notable.receiver.GroupEvent.Answer
import com.ethran.notable.receiver.GroupEvent.Connection
import com.ethran.notable.receiver.GroupEvent.Done
import com.ethran.notable.receiver.GroupEvent.Failed
import com.ethran.notable.receiver.GroupEvent.P2p
import com.ethran.notable.receiver.GroupEvent.Renewed
import com.ethran.notable.receiver.GroupEvent.RetryDue
import com.ethran.notable.receiver.GroupEvent.Settings
import com.ethran.notable.receiver.GroupEvent.TimedOut
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress

/** The decisions about Notable's Wi-Fi Direct group, for the orders of events seen on devices. */
class DirectGroupModelTest {
    private val credentials = DirectCredentials("DIRECT-NT-abcd", "passphrase")
    private val renewed = DirectCredentials("DIRECT-NT-wxyz", "other")
    private val address: InetAddress = InetAddress.getByName("192.168.49.1")
    private val ours = SeenGroup(credentials.name, isOwner = true, address)
    private val foreign = SeenGroup("DIRECT-xy-Printer", isOwner = true, address)

    /** Feeds events one by one, keeping the model, and records what each asked for. */
    private inner class Group(var model: GroupModel = GroupModel()) {
        var actions: List<GroupAction> = emptyList()

        fun on(event: GroupEvent): List<GroupAction> {
            val (next, asked) = decideGroup(model, event)
            model = next
            actions = asked
            return asked
        }

        val opId get() = checkNotNull(model.op) { "no request under way" }.id

        /** Enabled, with P2P on and the group asked about. */
        fun enabled(): Group = apply {
            on(Settings(wanted = true, permitted = true, credentials))
            on(P2p(true))
        }
    }

    @Test
    fun enabled_asks_thenCreates_andIsUpOnceTheGroupForms() {
        val group = Group()
        assertEquals(emptyList<GroupAction>(), group.on(Settings(true, true, credentials)))
        assertEquals(DirectState.Starting, group.model.state)
        assertEquals(listOf(Query(1)), group.on(P2p(true)))
        assertEquals(listOf(Create(2, credentials, anyBand = false)), group.on(Answer(1, null)))
        assertEquals(emptyList<GroupAction>(), group.on(Connection(ours)))
        assertEquals(DirectState.Up("192.168.49.1"), group.model.state)
        assertEquals(address, group.model.address)
        assertNull(group.model.op)
    }

    @Test
    fun ourGroupFromAnEarlierRun_isReused() {
        val group = Group().enabled()
        assertEquals(emptyList<GroupAction>(), group.on(Answer(group.opId, ours)))
        assertEquals(DirectState.Up("192.168.49.1"), group.model.state)
    }

    @Test
    fun settingOffAtStart_removesOurGroupLeftOver_butNotAnotherAppsGroup() {
        val leftOver = Group()
        leftOver.on(Settings(wanted = false, permitted = true, credentials))
        leftOver.on(P2p(true))
        assertEquals(listOf(Remove(2, credentials.name)), leftOver.on(Answer(1, ours)))
        assertEquals(DirectState.Off, leftOver.model.state)

        val other = Group()
        other.on(Settings(wanted = false, permitted = true, credentials))
        other.on(P2p(true))
        assertEquals(emptyList<GroupAction>(), other.on(Answer(1, foreign)))
    }

    @Test
    fun anotherAppsGroup_isLeftAlone_andOursIsMadeOnceAndroidReportsItGone() {
        val group = Group().enabled()
        assertEquals(emptyList<GroupAction>(), group.on(Answer(group.opId, foreign)))
        assertEquals(DirectState.Failed(DirectFailure.ForeignGroup), group.model.state)
        // No polling: nothing is asked until the broadcast.
        assertEquals(false, group.model.waiting)
        assertEquals(listOf(Create(2, credentials, anyBand = false)), group.on(Connection(null)))
    }

    @Test
    fun disabledWhileCreating_removesTheGroupWhenItForms() {
        val group = Group().enabled()
        group.on(Answer(group.opId, null))
        assertEquals(emptyList<GroupAction>(), group.on(Settings(false, true, credentials)))
        assertEquals(DirectState.Off, group.model.state)
        assertEquals(listOf(Remove(3, credentials.name)), group.on(Connection(ours)))
        assertNull(group.model.address)
    }

    @Test
    fun enabledAgainWhileRemoving_makesItAgainOnceRemoved() {
        val group = Group().enabled()
        group.on(Answer(group.opId, ours))
        group.on(Settings(false, true, credentials))
        val removal = group.opId
        // Wanted again before the removal is answered: one request at a time.
        assertEquals(emptyList<GroupAction>(), group.on(Settings(true, true, credentials)))
        // Asked about once more, as the setting changed, then made.
        assertEquals(listOf(Query(removal + 1)), group.on(Done(removal)))
        assertEquals(listOf(Create(removal + 2, credentials, anyBand = false)), group.on(Answer(removal + 1, null)))
    }

    @Test
    fun renewedWhileCreating_removesTheOldGroupWhenItForms_thenMakesTheNewOne() {
        val group = Group().enabled()
        group.on(Answer(group.opId, null))
        assertEquals(emptyList<GroupAction>(), group.on(Renewed(credentials, renewed)))
        assertEquals(listOf(Remove(3, credentials.name)), group.on(Connection(ours)))
        assertNull("the old network isn't listened on", group.model.address)
        assertEquals(listOf(Create(4, renewed, anyBand = false)), group.on(Done(3)))
        // Still reported for a moment after its removal: ours, not another app's, and the
        // creation of the new one goes on.
        assertEquals(emptyList<GroupAction>(), group.on(Connection(ours)))
        assertEquals(4L, group.opId)
        assertEquals(DirectState.Starting, group.model.state)
        assertEquals(emptyList<GroupAction>(), group.on(Connection(ours.copy(name = renewed.name))))
        assertEquals(DirectState.Up("192.168.49.1"), group.model.state)
        assertNull(group.model.op)
    }

    @Test
    fun aBroadcastWhileAsking_answersTheQuery_andItsLateAnswerIsIgnored() {
        val group = Group().enabled()
        val query = group.opId
        assertEquals(emptyList<GroupAction>(), group.on(Connection(ours)))
        assertEquals(DirectState.Up("192.168.49.1"), group.model.state)
        assertEquals(emptyList<GroupAction>(), group.on(Answer(query, null)))
        assertEquals(DirectState.Up("192.168.49.1"), group.model.state)
    }

    @Test
    fun disabledWhileAsking_removesTheGroupABroadcastReports() {
        val group = Group().enabled()
        val query = group.opId
        group.on(Settings(false, true, credentials))
        assertEquals(listOf(Remove(query + 1, credentials.name)), group.on(Connection(ours)))
    }

    @Test
    fun recheckTimingOut_keepsTheGroupUp_andAsksAgainAfterTheBackoff() {
        val group = Group().enabled()
        group.on(Answer(group.opId, ours))
        val query = group.on(Settings(true, true, credentials)).single() as Query
        assertEquals(listOf(RetryIn(2_000)), group.on(TimedOut(query.opId)))
        assertEquals(address, group.model.address)
        assertEquals(DirectState.Up("192.168.49.1"), group.model.state)
        assertEquals(listOf(Query(query.opId + 1)), group.on(RetryDue))
    }

    @Test
    fun settingsAgain_asksAboutTheGroup_withoutDroppingItsAddress() {
        val group = Group().enabled()
        group.on(Answer(group.opId, ours))
        // Back in the foreground: a broadcast may have been missed.
        val query = group.on(Settings(true, true, credentials)).single() as Query
        assertEquals(address, group.model.address)
        assertEquals(emptyList<GroupAction>(), group.on(Answer(query.opId, ours)))
        assertEquals(DirectState.Up("192.168.49.1"), group.model.state)
    }

    @Test
    fun renewal_raceWithAnOlderSettings_keepsTheNewName() {
        val group = Group().enabled()
        group.on(Answer(group.opId, ours))
        group.on(Renewed(credentials, renewed))
        // The settings, read before the renewal, arrive after it with the old credentials.
        group.on(Settings(true, true, credentials))
        assertEquals(renewed, group.model.credentials)
        assertEquals(setOf(credentials.name), group.model.retired)
    }

    @Test
    fun p2pOffWhileAsking_dropsTheRequest_andItsLateAnswerIsIgnored() {
        val group = Group().enabled()
        val query = group.opId
        group.on(P2p(false))
        assertEquals(DirectState.WifiOff, group.model.state)
        assertNull(group.model.op)
        assertEquals(emptyList<GroupAction>(), group.on(Answer(query, foreign)))
        assertEquals(GroupView.None, group.model.group)
        assertEquals(listOf(Query(query + 1)), group.on(P2p(true)))
    }

    @Test
    fun unansweredCreation_isAskedAboutAgainAfterABackoff_andALateGroupIsUp() {
        val group = Group().enabled()
        group.on(Answer(group.opId, null))
        val creation = group.opId
        assertEquals(listOf(RetryIn(2_000)), group.on(TimedOut(creation)))
        assertEquals(DirectState.Starting, group.model.state)
        // The group forms late: up, and the retry finds nothing to do.
        group.on(Connection(ours))
        assertEquals(DirectState.Up("192.168.49.1"), group.model.state)
        assertEquals(emptyList<GroupAction>(), group.on(TimedOut(creation)))
        assertEquals(emptyList<GroupAction>(), group.on(RetryDue))
        assertNull(group.model.op)
    }

    @Test
    fun busy_isRetriedWithoutAFailureShown_andError_fallsBackToAnyBand() {
        val group = Group().enabled()
        group.on(Answer(group.opId, null))
        assertEquals(listOf(RetryIn(2_000)), group.on(Failed(group.opId, P2pError.BUSY)))
        assertEquals(DirectState.Starting, group.model.state)

        group.on(RetryDue)
        group.on(Answer(group.opId, null))
        assertEquals(listOf(RetryIn(4_000)), group.on(Failed(group.opId, P2pError.ERROR)))
        assertEquals(DirectState.Failed(DirectFailure.CannotStart(P2pError.ERROR)), group.model.state)

        group.on(RetryDue)
        assertEquals(listOf(Create(group.opId + 1, credentials, anyBand = true)), group.on(Answer(group.opId, null)))
    }

    @Test
    fun failures_backOffUpToAMinute_andAP2pChangeResetsIt() {
        val group = Group().enabled()
        val delays = (1..8).map {
            group.on(RetryDue)
            (group.on(Failed(group.opId, P2pError.ERROR)).single() as RetryIn).millis
        }
        assertEquals(listOf(2_000L, 4_000, 8_000, 16_000, 32_000, 60_000, 60_000, 60_000), delays)
        // Nothing is asked while a retry is due.
        assertEquals(emptyList<GroupAction>(), group.on(Connection(null)))
        group.on(P2p(false))
        assertEquals(listOf(Query(group.model.lastOpId + 1)), group.on(P2p(true)))
        assertEquals(0, group.model.failures)
    }

    @Test
    fun failedRemoval_isRetried() {
        val group = Group().enabled()
        group.on(Answer(group.opId, ours))
        group.on(Settings(false, true, credentials))
        assertEquals(listOf(RetryIn(2_000)), group.on(Failed(group.opId, P2pError.BUSY)))
        group.on(RetryDue)
        assertEquals(listOf(Remove(group.opId + 1, credentials.name)), group.on(Answer(group.opId, ours)))
    }

    @Test
    fun enablingWithoutPermission_waitsUntilPermissionIsGranted() {
        val group = Group()
        group.on(Settings(wanted = true, permitted = false, credentials))
        assertEquals(emptyList<GroupAction>(), group.on(P2p(true)))
        assertEquals(DirectState.NeedsPermission, group.model.state)
        assertEquals(listOf(Query(1)), group.on(Settings(wanted = true, permitted = true, credentials)))
        assertEquals(DirectState.Starting, group.model.state)
    }

    @Test
    fun staleAnswers_areIgnored() {
        val group = Group().enabled()
        val before = group.model
        assertEquals(emptyList<GroupAction>(), group.on(Answer(before.lastOpId + 5, ours)))
        assertEquals(emptyList<GroupAction>(), group.on(Done(0)))
        assertEquals(emptyList<GroupAction>(), group.on(Failed(0, P2pError.ERROR)))
        assertEquals(before, group.model)
    }

    @Test
    fun aGroupWeOnlyJoined_isNotOurs() {
        val group = Group().enabled()
        group.on(Answer(group.opId, ours.copy(isOwner = false)))
        assertEquals(DirectState.Failed(DirectFailure.ForeignGroup), group.model.state)
        assertNull(group.model.address)
    }

    @Test
    fun credentialsAreNotLogged() {
        assertEquals("DirectCredentials(DIRECT-NT-abcd)", credentials.toString())
    }
}
