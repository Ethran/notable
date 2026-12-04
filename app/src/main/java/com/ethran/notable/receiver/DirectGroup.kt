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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

/** What the Wi-Fi Direct network is doing, for the settings screen. */
sealed interface DirectState {
    data object Off : DirectState
    data object NeedsPermission : DirectState
    data object WifiOff : DirectState
    data object Starting : DirectState
    data class Up(val address: String) : DirectState
    data class Failed(val reason: String) : DirectState
}

/** The network a computer joins: [name] is its SSID, [passphrase] its WPA2 password. */
data class DirectCredentials(val name: String, val passphrase: String)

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
 * Its state is kept and changed on the main thread, where Android delivers the P2P callbacks.
 */
// Every P2P call is behind hasPermission().
@SuppressLint("MissingPermission")
@Singleton
class DirectGroup @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val logger = ShipBook.getLogger("DirectGroup")
    private val main = Handler(Looper.getMainLooper())
    private val manager: WifiP2pManager? by lazy { context.getSystemService(WifiP2pManager::class.java) }

    // One channel for the app's life: closing a channel may end the group it created.
    private val channel: WifiP2pManager.Channel? by lazy {
        manager?.initialize(context, Looper.getMainLooper(), null)
    }

    private val prefs by lazy { context.getSharedPreferences("pdf_receiver", Context.MODE_PRIVATE) }
    private val credentialsMutex = Mutex()
    private val _credentials = MutableStateFlow<DirectCredentials?>(null)

    /** The network's name and password, once made; [loadCredentials] reads them. */
    val credentials: StateFlow<DirectCredentials?> = _credentials.asStateFlow()

    private val _state = MutableStateFlow<DirectState>(DirectState.Off)
    val state: StateFlow<DirectState> = _state.asStateFlow()

    private val _address = MutableStateFlow<InetAddress?>(null)

    /** The tablet's address on our group while it is up, for the receiver to listen on. */
    val address: StateFlow<InetAddress?> = _address.asStateFlow()

    // Main thread only, from here on.
    private var enabled = false
    private var listening = false

    // Null until Android has said.
    private var p2pEnabled: Boolean? = null

    // A group query or creation is under way; cleared by its answer (for a creation, the group
    // forming), or after a timeout, in case the answer never comes.
    private var asking = false
    private var fallbackBand = false

    // Names of our groups from before the password was renewed: removed when seen.
    private val retiredNames = mutableSetOf<String>()

    private val retry = Runnable { reconcile() }
    private val askTimedOut = Runnable {
        asking = false
        reconcile()
    }

    fun hasPermission(): Boolean = isSupported &&
            ContextCompat.checkSelfPermission(context, PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** The stored network name and password; made and stored first if [create] and there are none. */
    suspend fun loadCredentials(create: Boolean = false): DirectCredentials? = credentialsMutex.withLock {
        _credentials.value ?: withContext(Dispatchers.IO) {
            val name = prefs.getString(NAME_KEY, null)
            val passphrase = prefs.getString(PASSPHRASE_KEY, null)
            if (name != null && passphrase != null) DirectCredentials(name, passphrase)
            else if (create) newCredentials().takeIf { store(it) }
            else null
        }.also { _credentials.value = it }
    }

    /**
     * Replaces the network's name and password, so computers with the old ones can't join from now
     * on; the old group is removed and a new one made. False when they couldn't be stored, and the
     * old ones stay.
     */
    suspend fun renewCredentials(): Boolean {
        val (old, new) = credentialsMutex.withLock {
            val old = _credentials.value
            val new = newCredentials()
            if (!withContext(Dispatchers.IO) { store(new) }) return false
            _credentials.value = new
            old to new
        }
        logger.i("New network ${new.name}")
        withContext(Dispatchers.Main.immediate) {
            old?.let { retiredNames += it.name }
            if (enabled) reconcile() else if (hasPermission()) removeOurs()
        }
        return true
    }

    private fun store(credentials: DirectCredentials): Boolean = prefs.edit()
        .putString(NAME_KEY, credentials.name).putString(PASSPHRASE_KEY, credentials.passphrase)
        .commit()

    /**
     * Keeps our group up while [on], or removes it. Called with the setting whenever the receiver
     * starts, so it also picks up a group that outlived Notable, and removes one when the setting is
     * off.
     */
    suspend fun setEnabled(on: Boolean) {
        val credentials = loadCredentials(create = on)
        withContext(Dispatchers.Main.immediate) { applyEnabled(on && credentials != null) }
    }

    @MainThread
    private fun applyEnabled(on: Boolean) {
        checkMainThread("DirectGroup.applyEnabled")
        if (!hasPermission()) {
            enabled = false
            _state.value = if (on) DirectState.NeedsPermission else DirectState.Off
            return
        }
        if (!on) {
            if (enabled) logger.i("Disabled")
            enabled = false
            main.removeCallbacks(retry)
            publish(null)
            _state.value = DirectState.Off
            removeOurs()
            return
        }
        if (!enabled) logger.i("Enabled")
        enabled = true
        if (_state.value == DirectState.Off || _state.value == DirectState.NeedsPermission)
            _state.value = DirectState.Starting
        listen()
        reconcile()
    }

    /** Registers for P2P broadcasts, once: kept for the app's life, so a late group is seen. */
    @MainThread
    private fun listen() {
        checkMainThread("DirectGroup.listen")
        if (listening) return
        val manager = manager
        val channel = channel
        if (manager == null || channel == null) {
            _state.value = DirectState.Failed("This tablet has no Wi-Fi Direct")
            return
        }
        listening = true
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        // Exported: only the system can send these protected broadcasts, and a not-exported
        // receiver misses the replay of the current state ("Exported Denial" from uid -1).
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        // Asked as well: the broadcast may come late, and a request also wakes P2P up.
        manager.requestP2pState(channel) { onP2pState(it == WifiP2pManager.WIFI_P2P_STATE_ENABLED) }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> onP2pState(
                    intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) ==
                            WifiP2pManager.WIFI_P2P_STATE_ENABLED
                )

                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> onConnection(
                    IntentCompat.getParcelableExtra(
                        intent, WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java
                    ),
                    IntentCompat.getParcelableExtra(
                        intent, WifiP2pManager.EXTRA_WIFI_P2P_GROUP, WifiP2pGroup::class.java
                    ),
                )
            }
        }
    }

    @MainThread
    private fun onP2pState(on: Boolean) {
        checkMainThread("DirectGroup.onP2pState")
        if (on == p2pEnabled) return
        p2pEnabled = on
        if (!on) {
            // Sleep or Wi-Fi off: the group is gone, and nothing asked for comes back.
            asking = false
            main.removeCallbacks(askTimedOut)
            publish(null)
            if (enabled) _state.value = DirectState.WifiOff
            return
        }
        if (enabled && _state.value == DirectState.WifiOff) _state.value = DirectState.Starting
        reconcile()
    }

    @MainThread
    private fun onConnection(info: WifiP2pInfo?, group: WifiP2pGroup?) {
        checkMainThread("DirectGroup.onConnection")
        if (info?.groupFormed == true) {
            asking = false
            main.removeCallbacks(askTimedOut)
        }
        val ours = info?.groupFormed == true && info.isGroupOwner && group != null && isOurs(group)
        when {
            // A creation that completed after disabling, or a group from before a new password.
            ours && (!enabled || group.networkName in retiredNames) -> remove(group)
            ours -> publish(info.groupOwnerAddress)
            else -> {
                publish(null)
                reconcile()
            }
        }
    }

    /** Reuses our group, or makes it when there is none. */
    @MainThread
    private fun reconcile() {
        checkMainThread("DirectGroup.reconcile")
        val manager = manager ?: return
        val channel = channel ?: return
        if (!enabled || asking || p2pEnabled != true) return
        startAsking()
        manager.requestGroupInfo(channel) { group ->
            asking = false
            main.removeCallbacks(askTimedOut)
            when {
                !enabled -> if (group != null && isOurs(group)) remove(group)
                group == null -> create()
                isOurs(group) && group.networkName in retiredNames -> remove(group)
                isOurs(group) -> manager.requestConnectionInfo(channel) { info ->
                    if (enabled && info.groupFormed && info.isGroupOwner) publish(info.groupOwnerAddress)
                }

                else -> {
                    _state.value = DirectState.Failed("Another Wi-Fi Direct connection is active")
                    publish(null)
                    retryLater()
                }
            }
        }
    }

    @MainThread
    private fun create() {
        checkMainThread("DirectGroup.create")
        val manager = manager ?: return
        val channel = channel ?: return
        val credentials = _credentials.value ?: return
        val config = WifiP2pConfig.Builder()
            .setNetworkName(credentials.name)
            .setPassphrase(credentials.passphrase)
            .enablePersistentMode(false)
            .setGroupOperatingBand(
                if (fallbackBand) WifiP2pConfig.GROUP_OWNER_BAND_AUTO
                else WifiP2pConfig.GROUP_OWNER_BAND_5GHZ
            )
            .build()
        logger.i("Creating the group ${credentials.name}")
        startAsking()
        manager.createGroup(channel, config, object : WifiP2pManager.ActionListener {
            // Only the request: the group is up once CONNECTION_CHANGED says so.
            override fun onSuccess() {}

            override fun onFailure(reason: Int) {
                asking = false
                main.removeCallbacks(askTimedOut)
                logger.w("createGroup failed: ${reasonName(reason)}")
                if (reason == WifiP2pManager.ERROR) fallbackBand = true
                // BUSY: P2P is still starting, and ENABLED comes next. Retried anyway, in case.
                if (reason != WifiP2pManager.BUSY && enabled)
                    _state.value = DirectState.Failed("Can't start Wi-Fi Direct (${reasonName(reason)})")
                retryLater()
            }
        })
    }

    @MainThread
    private fun startAsking() {
        checkMainThread("DirectGroup.startAsking")
        asking = true
        main.removeCallbacks(askTimedOut)
        main.postDelayed(askTimedOut, ASK_TIMEOUT_MILLIS)
    }

    @MainThread
    private fun retryLater() {
        checkMainThread("DirectGroup.retryLater")
        main.removeCallbacks(retry)
        if (enabled) main.postDelayed(retry, RETRY_MILLIS)
    }

    /** Ends our group, if it is up; another app's is left alone. */
    @MainThread
    private fun removeOurs() {
        checkMainThread("DirectGroup.removeOurs")
        val manager = manager ?: return
        val channel = channel ?: return
        manager.requestGroupInfo(channel) { group ->
            if (group != null && isOurs(group) && (!enabled || group.networkName in retiredNames))
                remove(group)
        }
    }

    @MainThread
    private fun remove(group: WifiP2pGroup) {
        checkMainThread("DirectGroup.remove")
        val manager = manager ?: return
        val channel = channel ?: return
        val name = group.networkName
        logger.i("Removing the group $name")
        manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                retiredNames -= name
            }

            override fun onFailure(reason: Int) {
                logger.w("removeGroup failed: ${reasonName(reason)}")
            }
        })
    }

    @MainThread
    private fun publish(address: InetAddress?) {
        checkMainThread("DirectGroup.publish")
        if (address != null) _state.value = DirectState.Up(address.hostAddress.orEmpty())
        // The group is gone, but wanted: it is being made again.
        else if (enabled && _state.value is DirectState.Up) _state.value = DirectState.Starting
        _address.value = address
    }

    private fun isOurs(group: WifiP2pGroup) = group.isGroupOwner &&
            (group.networkName == _credentials.value?.name || group.networkName in retiredNames)

    companion object {
        /** Wi-Fi Direct without the location permission needs Android 13. */
        val isSupported: Boolean
            get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

        const val PERMISSION = Manifest.permission.NEARBY_WIFI_DEVICES

        private const val NAME_KEY = "direct_name"
        private const val PASSPHRASE_KEY = "direct_passphrase"
        private const val RETRY_MILLIS = 2000L
        private const val ASK_TIMEOUT_MILLIS = 10_000L

        // No look-alikes (0/O, 1/l/I), so the password can be typed from the screen.
        private const val ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"

        /** Android requires the name to start with DIRECT- and two characters. */
        fun newCredentials(random: SecureRandom = SecureRandom()): DirectCredentials {
            fun pick(n: Int) = String(CharArray(n) { ALPHABET[random.nextInt(ALPHABET.length)] })
            return DirectCredentials("DIRECT-NT-${pick(4)}", pick(16))
        }

        private fun reasonName(reason: Int) = when (reason) {
            WifiP2pManager.ERROR -> "error"
            WifiP2pManager.P2P_UNSUPPORTED -> "unsupported"
            WifiP2pManager.BUSY -> "busy"
            else -> "code $reason"
        }
    }
}
