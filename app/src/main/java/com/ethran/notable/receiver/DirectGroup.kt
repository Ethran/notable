package com.ethran.notable.receiver

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import com.ethran.notable.di.ApplicationScope
import com.ethran.notable.utils.checkMainThread
import dagger.hilt.android.qualifiers.ApplicationContext
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.net.InetAddress
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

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
 * What to do is decided by [GroupKeeper]; this class turns Android's broadcasts into its inputs,
 * and its requests into P2P calls. All of it on the main thread, where Android delivers the P2P
 * callbacks.
 *
 * Known gap: the P2P channel isn't made again if the framework drops it; Direct then stays off
 * until Notable restarts.
 */
// Every P2P call is made only once permitted: the keeper asks nothing until then.
@SuppressLint("MissingPermission")
@Singleton
class DirectGroup @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val secrets: ReceiverSecrets,
    @param:ApplicationScope scope: CoroutineScope,
) {
    private val logger = ShipBook.getLogger("DirectGroup")
    private val manager: WifiP2pManager? by lazy { context.getSystemService(WifiP2pManager::class.java) }

    // One channel for the app's life: closing a channel may end the group it created.
    private val channel: WifiP2pManager.Channel? by lazy {
        manager?.initialize(context, Looper.getMainLooper(), null)
    }

    private val keeper = GroupKeeper(Requests())

    // Main thread only. Null until the receiver first says whether it is enabled.
    private val inputs = MutableStateFlow<GroupInputs?>(null)
    private val noDirect = MutableStateFlow(false)
    private var listening = false

    val state: StateFlow<DirectState> = combine(keeper.state, noDirect) { state, noDirect ->
        if (noDirect) DirectState.Failed(DirectFailure.NoDirect) else state
    }.stateIn(scope, SharingStarted.Eagerly, DirectState.Off)

    /** The tablet's address on our group while it is up, for the receiver to listen on. */
    val address: StateFlow<InetAddress?> = keeper.address

    init {
        if (isSupported) scope.launch(Dispatchers.Main) { keeper.keep(inputs.filterNotNull()) }
    }

    private fun hasPermission(): Boolean = isSupported &&
            ContextCompat.checkSelfPermission(context, PERMISSION) == PackageManager.PERMISSION_GRANTED

    /**
     * Keeps our group up while [on], or removes it. Called with the setting whenever the receiver
     * starts, so it also picks up a group that outlived Notable, and removes one when the setting is
     * off.
     */
    suspend fun setEnabled(on: Boolean) {
        if (!isSupported) return
        val credentials = secrets.loadDirectCredentials(create = on)
        // Never turned on: no group of ours to remove, and no P2P channel to open.
        if (!on && credentials == null) return
        withContext(Dispatchers.Main.immediate) { apply(on, credentials) }
    }

    /** Reapplies a permission grant when the user's Wi-Fi Direct setting is already on. */
    suspend fun recheckPermission() = withContext(Dispatchers.Main.immediate) {
        inputs.value?.takeIf { it.wanted }?.let { apply(true, it.credentials) }
    }

    @MainThread
    private fun apply(on: Boolean, credentials: DirectCredentials?) {
        checkMainThread("DirectGroup.apply")
        val permitted = hasPermission()
        if (on != (inputs.value?.wanted ?: false)) logger.i(if (on) "Enabled" else "Disabled")
        noDirect.value = on && permitted && (manager == null || channel == null)
        inputs.value = GroupInputs(on, permitted, credentials, inputs.value?.p2pOn)
        // Also when nothing changed: broadcasts may have been missed in the background.
        keeper.lookAgain()
        if (permitted) listen()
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
        manager.requestP2pState(channel) { onP2pState(it == WifiP2pManager.WIFI_P2P_STATE_ENABLED) }
    }

    @MainThread
    private fun onP2pState(on: Boolean) {
        checkMainThread("DirectGroup.onP2pState")
        inputs.update { it?.copy(p2pOn = on) }
    }

    // Registered without a handler, so it runs on the main thread.
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> onP2pState(
                    intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                )

                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> keeper.lookAgain()
            }
        }
    }

    /** The keeper's requests as P2P calls, answered on the main thread. */
    private inner class Requests : P2pRequests {
        override suspend fun group(): SeenGroup? = suspendCancellableCoroutine { cont ->
            p2p { manager, channel ->
                manager.requestGroupInfo(channel) { group ->
                    if (!cont.isActive) return@requestGroupInfo
                    if (group == null || !group.isGroupOwner) {
                        cont.resume(group?.let { SeenGroup(it.networkName, isOwner = false) })
                    } else manager.requestConnectionInfo(channel) { info ->
                        val address = info?.takeIf { it.groupFormed && it.isGroupOwner }?.groupOwnerAddress
                        cont.resume(SeenGroup(group.networkName, isOwner = true, address))
                    }
                }
            }
        }

        override suspend fun create(credentials: DirectCredentials) {
            logger.i("Creating the group ${credentials.name}")
            val config = WifiP2pConfig.Builder()
                .setNetworkName(credentials.name)
                .setPassphrase(credentials.passphrase)
                .enablePersistentMode(false)
                .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
                .build()
            request("createGroup") { manager, channel, listener -> manager.createGroup(channel, config, listener) }
        }

        override suspend fun remove(name: String) {
            logger.i("Removing the group $name")
            request("removeGroup") { manager, channel, listener -> manager.removeGroup(channel, listener) }
        }

        private inline fun p2p(call: (WifiP2pManager, WifiP2pManager.Channel) -> Unit) {
            val manager = manager ?: throw P2pException(WifiP2pManager.P2P_UNSUPPORTED)
            val channel = channel ?: throw P2pException(WifiP2pManager.P2P_UNSUPPORTED)
            call(manager, channel)
        }

        private suspend fun request(
            name: String,
            call: (WifiP2pManager, WifiP2pManager.Channel, WifiP2pManager.ActionListener) -> Unit,
        ) = suspendCancellableCoroutine { cont ->
            p2p { manager, channel ->
                call(manager, channel, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() = cont.resume(Unit)

                    override fun onFailure(reason: Int) {
                        logger.w("$name failed with reason $reason")
                        cont.resumeWithException(P2pException(reason))
                    }
                })
            }
        }
    }

    companion object {
        /** Wi-Fi Direct without the location permission needs Android 13. */
        val isSupported: Boolean
            get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

        const val PERMISSION = Manifest.permission.NEARBY_WIFI_DEVICES
    }
}
