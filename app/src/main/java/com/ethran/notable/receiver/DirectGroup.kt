package com.ethran.notable.receiver

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.ethran.notable.utils.checkMainThread
import dagger.hilt.android.qualifiers.ApplicationContext
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.net.InetAddress
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Notable's own Wi-Fi network (a Wi-Fi Direct group with the tablet as access point), which a
 * computer joins like any Wi-Fi network to push PDFs without USB. Experimental, Android 13+.
 *
 * While enabled, it keeps our group up and gives its [address]. The group stays up when Notable
 * goes to the background, so the computer stays joined; Android ends it when the tablet sleeps or
 * Wi-Fi goes off, and it is made again once Wi-Fi is back. Disabling removes it, including one that
 * forms only afterwards, or one left by an earlier run of Notable. A group of another app is left
 * alone.
 *
 * What to do is decided by [decideGroup]; this class only turns Android's callbacks into its
 * events, and its actions into requests. All of it on the main thread, where Android delivers the
 * P2P callbacks.
 *
 * Known gap: the P2P channel isn't made again if the framework drops it; Direct then stays off
 * until Notable restarts.
 */
// Every P2P call is made only once the model is permitted (see GroupModel.permitted).
@SuppressLint("MissingPermission")
@Singleton
class DirectGroup @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val secrets: ReceiverSecrets,
) {
    private val logger = ShipBook.getLogger("DirectGroup")
    private val main = Handler(Looper.getMainLooper())
    private val manager: WifiP2pManager? by lazy { context.getSystemService(WifiP2pManager::class.java) }

    // One channel for the app's life: closing a channel may end the group it created.
    private val channel: WifiP2pManager.Channel? by lazy {
        manager?.initialize(context, Looper.getMainLooper(), null)
    }

    private val _state = MutableStateFlow<DirectState>(DirectState.Off)
    val state: StateFlow<DirectState> = _state.asStateFlow()

    private val _address = MutableStateFlow<InetAddress?>(null)

    /** The tablet's address on our group while it is up, for the receiver to listen on. */
    val address: StateFlow<InetAddress?> = _address.asStateFlow()

    // Main thread only, from here on.
    private var model = GroupModel()
    private var listening = false
    private val retry = Runnable { dispatch(GroupEvent.RetryDue) }

    fun hasPermission(): Boolean = isSupported &&
            ContextCompat.checkSelfPermission(context, PERMISSION) == PackageManager.PERMISSION_GRANTED

    /**
     * Keeps our group up while [on], or removes it. Called with the setting whenever the receiver
     * starts, so it also picks up a group that outlived Notable, and removes one when the setting is
     * off.
     */
    suspend fun setEnabled(on: Boolean) {
        if (!isSupported) return
        val credentials = secrets.loadDirectCredentials(create = on)
        if (!on && credentials == null) return
        // Read again on the main thread: a renewal in between has been dispatched by then.
        withContext(Dispatchers.Main.immediate) { applySettings(on, secrets.directCredentials.value) }
    }

    /** Reapplies a permission grant when the user's Wi-Fi Direct setting is already on. */
    suspend fun recheckPermission() = withContext(Dispatchers.Main.immediate) {
        if (model.wanted) applySettings(true, secrets.directCredentials.value)
    }

    /**
     * Replaces the network's name and password, so computers with the old ones can't join from now
     * on; the old group is removed and a new one made. False when they couldn't be stored, and the
     * old ones stay.
     */
    suspend fun renewCredentials(): Boolean = withContext(NonCancellable) {
        // Not cancellable: once the new ones are stored, the group must hear of them, or the old
        // network would stay up while the settings show the new password.
        val old = secrets.directCredentials.value
        val credentials = secrets.renewDirectCredentials() ?: return@withContext false
        logger.i("New network ${credentials.name}")
        withContext(Dispatchers.Main.immediate) { dispatch(GroupEvent.Renewed(old, credentials)) }
        true
    }

    @MainThread
    private fun applySettings(on: Boolean, credentials: DirectCredentials?) {
        checkMainThread("DirectGroup.applySettings")
        val permitted = hasPermission()
        if (permitted && (manager == null || channel == null)) {
            _state.value = if (on) DirectState.Failed(DirectFailure.NoDirect) else DirectState.Off
            return
        }
        if (permitted) listen()
        dispatch(GroupEvent.Settings(wanted = on, permitted = permitted, credentials = credentials))
    }

    @MainThread
    private fun dispatch(event: GroupEvent) {
        checkMainThread("DirectGroup.dispatch")
        val (next, actions) = decideGroup(model, event)
        if (next.wanted != model.wanted) logger.i(if (next.wanted) "Enabled" else "Disabled")
        model = next
        _state.value = next.state
        _address.value = next.address
        actions.forEach(::perform)
    }

    @MainThread
    private fun perform(action: GroupAction) {
        checkMainThread("DirectGroup.perform")
        val manager = manager ?: return
        val channel = channel ?: return
        when (action) {
            is GroupAction.Query -> {
                answerWithin(action.opId)
                manager.requestGroupInfo(channel) { group ->
                    if (group == null || !group.isGroupOwner) {
                        dispatch(GroupEvent.Answer(action.opId, group?.let { SeenGroup(it.networkName, false) }))
                    } else manager.requestConnectionInfo(channel) { info ->
                        val address = info?.takeIf { it.groupFormed && it.isGroupOwner }?.groupOwnerAddress
                        dispatch(GroupEvent.Answer(action.opId, SeenGroup(group.networkName, true, address)))
                    }
                }
            }

            is GroupAction.Create -> {
                logger.i("Creating the group ${action.credentials.name}")
                answerWithin(action.opId)
                val config = WifiP2pConfig.Builder()
                    .setNetworkName(action.credentials.name)
                    .setPassphrase(action.credentials.passphrase)
                    .enablePersistentMode(false)
                    .setGroupOperatingBand(
                        if (action.anyBand) WifiP2pConfig.GROUP_OWNER_BAND_AUTO
                        else WifiP2pConfig.GROUP_OWNER_BAND_5GHZ
                    )
                    .build()
                // Answered by the group forming (CONNECTION_CHANGED), or by a failure.
                manager.createGroup(channel, config, listener("createGroup", action.opId) {})
            }

            is GroupAction.Remove -> {
                logger.i("Removing the group ${action.name}")
                answerWithin(action.opId)
                manager.removeGroup(channel, listener("removeGroup", action.opId) {
                    dispatch(GroupEvent.Done(action.opId))
                })
            }

            is GroupAction.RetryIn -> {
                main.removeCallbacks(retry)
                main.postDelayed(retry, action.millis)
            }
        }
    }

    /** A request whose answer never comes is given up after a while (a stale timeout is ignored). */
    @MainThread
    private fun answerWithin(opId: Long) {
        checkMainThread("DirectGroup.answerWithin")
        main.postDelayed({ dispatch(GroupEvent.TimedOut(opId)) }, ANSWER_TIMEOUT_MILLIS)
    }

    private fun listener(request: String, opId: Long, done: () -> Unit) =
        object : WifiP2pManager.ActionListener {
            override fun onSuccess() = done()

            override fun onFailure(reason: Int) {
                val error = p2pError(reason)
                logger.w("$request failed: $error")
                dispatch(GroupEvent.Failed(opId, error))
            }
        }

    /** Registers for P2P broadcasts, once: kept for the app's life, so a late group is seen. */
    @MainThread
    private fun listen() {
        checkMainThread("DirectGroup.listen")
        if (listening) return
        val manager = manager ?: return
        val channel = channel ?: return
        listening = true
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        // Exported: only the system can send these protected broadcasts, and a not-exported
        // receiver misses the replay of the current state ("Exported Denial" from uid -1).
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        // Ask for the current state without waiting for the broadcast replay.
        manager.requestP2pState(channel) {
            dispatch(GroupEvent.P2p(it == WifiP2pManager.WIFI_P2P_STATE_ENABLED))
        }
    }

    // Registered without a handler, so it runs on the main thread.
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> dispatch(
                    GroupEvent.P2p(
                        intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) ==
                                WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    )
                )

                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> dispatch(
                    GroupEvent.Connection(
                        formedGroup(
                            IntentCompat.getParcelableExtra(
                                intent, WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java
                            ),
                            IntentCompat.getParcelableExtra(
                                intent, WifiP2pManager.EXTRA_WIFI_P2P_GROUP, WifiP2pGroup::class.java
                            ),
                        )
                    )
                )
            }
        }
    }

    companion object {
        /** Wi-Fi Direct without the location permission needs Android 13. */
        val isSupported: Boolean
            get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

        const val PERMISSION = Manifest.permission.NEARBY_WIFI_DEVICES

        private const val ANSWER_TIMEOUT_MILLIS = 10_000L

        private fun formedGroup(info: WifiP2pInfo?, group: WifiP2pGroup?): SeenGroup? {
            if (info?.groupFormed != true || group == null) return null
            val owner = info.isGroupOwner && group.isGroupOwner
            return SeenGroup(group.networkName, owner, info.groupOwnerAddress.takeIf { owner })
        }

        private fun p2pError(reason: Int) = when (reason) {
            WifiP2pManager.ERROR -> P2pError.ERROR
            WifiP2pManager.P2P_UNSUPPORTED -> P2pError.UNSUPPORTED
            WifiP2pManager.BUSY -> P2pError.BUSY
            else -> P2pError.OTHER
        }
    }
}
