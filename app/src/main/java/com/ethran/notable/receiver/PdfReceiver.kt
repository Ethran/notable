package com.ethran.notable.receiver

import android.content.Context
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.ethran.notable.BuildConfig
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.events.AppEvent
import com.ethran.notable.data.events.AppEventBus
import com.ethran.notable.di.ApplicationScope
import com.ethran.notable.io.getPdfPageCount
import com.ethran.notable.io.getReceivedFilesDir
import com.ethran.notable.navigation.DeepLink
import com.ethran.notable.navigation.DeepLinkResolver
import com.ethran.notable.navigation.DeepLinkResolver.Target
import com.ethran.notable.navigation.NavRequests
import com.ethran.notable.utils.IfCurrent
import dagger.hilt.android.qualifiers.ApplicationContext
import io.ktor.server.cio.CIO
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Receives PDFs pushed from a computer over HTTP ([pdfReceiver] has the endpoints), so that a
 * script can replace a PDF a notebook observes and turn to a page in one request, with an answer.
 *
 * It runs while the setting is on and Notable is in the foreground, and listens on 127.0.0.1: a
 * computer reaches it over USB with `adb forward tcp:8765 tcp:8765`. Any app on the tablet can
 * connect to 127.0.0.1 as well, so every write needs the token. With Wi-Fi Direct on
 * (experimental), it also listens on the address of Notable's own Wi-Fi network ([DirectGroup]).
 */
@Singleton
class PdfReceiver @Inject constructor(
    @param:ApplicationContext private val context: Context,
    // Lazy: the receiver is created at app start, before storage access is granted, and this opens
    // the database.
    private val deepLinkResolver: dagger.Lazy<DeepLinkResolver>,
    // Lazy for the same reason.
    private val pageDataManager: dagger.Lazy<PageDataManager>,
    private val navRequests: NavRequests,
    private val appEventBus: AppEventBus,
    val direct: DirectGroup,
    @param:ApplicationScope private val appScope: CoroutineScope,
) : DefaultLifecycleObserver, ReceiverHost {
    private val logger = ShipBook.getLogger("PdfReceiver")
    private var running: Job? = null

    private val tokenMutex = Mutex()
    private val _token = MutableStateFlow<String?>(null)

    /** The token a push must send, once loaded; it is made the first time the receiver runs. */
    val token: StateFlow<String?> = _token.asStateFlow()

    // In app-private storage, not in Notable's database: that is in shared storage, where other
    // apps with storage access, and copies made by sync tools, could read it.
    private val prefs by lazy { context.getSharedPreferences("pdf_receiver", Context.MODE_PRIVATE) }

    private val _listeningOn = MutableStateFlow<Set<String>>(emptySet())

    /** The addresses a listener is up on, so that the settings show when a network is ready. */
    val listeningOn: StateFlow<Set<String>> = _listeningOn.asStateFlow()

    /** Which listeners the settings ask for. */
    private data class Wanted(val usb: Boolean, val direct: Boolean)

    // Null until the settings are loaded: their defaults have Wi-Fi Direct off, which would remove
    // the group, and the computer would have to join it again.
    private fun wanted(): Wanted? = if (!GlobalAppSettings.loaded) null else GlobalAppSettings.current.let {
        Wanted(usb = it.receivePdfs, direct = it.receivePdfs && it.receiveOverDirect && DirectGroup.isSupported)
    }

    /** Every server's: a push's steps after its rename may outlast the server it came to. */
    private val pushes = Pushes()

    override fun onStart(owner: LifecycleOwner) {
        val previous = running
        running = appScope.launch {
            // The listeners of the last start stop first, so that no upload is running while
            // leftovers are deleted below.
            // Not cancellable: a stop and a start right after would otherwise skip the wait.
            withContext(NonCancellable) { previous?.cancelAndJoin() }
            snapshotFlow { wanted() }.collectLatest { wanted ->
                if (wanted == null) return@collectLatest
                // On every start: it also finds a group that outlived Notable, or removes it.
                direct.setEnabled(wanted.direct)
                if (!wanted.usb) return@collectLatest
                // Here, before any listener: a listener restarting would delete uploads in flight.
                try {
                    withContext(Dispatchers.IO) {
                        receiveDir.mkdirs()
                        deleteLeftoverParts(receiveDir)
                    }
                } catch (e: SecurityException) {
                    logger.e("Can't prepare the folder for received PDFs", e)
                }
                coroutineScope {
                    launch { serve(USB_HOST) { peer -> isInSubnet(peer, LOOPBACK, 8) } }
                    if (wanted.direct) launch { serveDirect() }
                }
            }
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        running?.cancel()
    }

    /** Serves on our Wi-Fi Direct group's address while the group is up. */
    private suspend fun serveDirect() {
        direct.address.collectLatest { address ->
            if (address == null) return@collectLatest
            // Retried: Android reports the group formed shortly before its address can be bound,
            // or read from its interface. No listener while the subnet is unknown, rather than a
            // guess at who is in it.
            while (true) {
                val prefix = withContext(Dispatchers.IO) { prefixLength(address) }
                if (prefix != null) serve(address.hostAddress!!, quiet = true) { peer ->
                    isInSubnet(peer, address, prefix)
                }
                delay(DIRECT_RETRY_MILLIS)
            }
        }
    }

    /**
     * Serves on [host] until cancelled, answering only peers that [isAllowedPeer] accepts. Returns
     * only when it couldn't start, which it reports unless [quiet] (the caller retries).
     */
    private suspend fun serve(
        host: String,
        quiet: Boolean = false,
        isAllowedPeer: (String) -> Boolean,
    ) {
        loadToken()
        val server = try {
            // Not cancellable: a server started while this was cancelled would be lost, and keep
            // the port. Cancellation is seen by awaitCancellation below, which stops it.
            withContext(NonCancellable + Dispatchers.IO) {
                // reuseAddress: connections of a computer that left the Wi-Fi Direct group without
                // closing them (it went to sleep) stay in CLOSING until the tablet restarts, and
                // would keep the next listener on that address from binding.
                embeddedServer(
                    CIO,
                    configure = {
                        connector { this.host = host; port = PORT }
                        reuseAddress = true
                    }
                ) { pdfReceiver(this@PdfReceiver, pushes, isAllowedPeer) }
                    .start(wait = false)
            }
        } catch (e: Exception) {
            if (quiet) {
                logger.d("Can't start the PDF receiver on $host yet: ${e.message}")
                return
            }
            logger.e("Can't start the PDF receiver on $host", e)
            appEventBus.tryEmit(AppEvent.ActionHint("Can't receive PDFs: ${e.message}", 5000))
            return
        }
        logger.i("Receiving PDFs on $host:$PORT")
        _listeningOn.update { it + host }
        try {
            awaitCancellation()
        } finally {
            _listeningOn.update { it - host }
            withContext(NonCancellable + Dispatchers.IO) { server.stop(100, 1000) }
            logger.i("Stopped receiving PDFs on $host")
        }
    }

    /** The stored token, made and stored if there is none yet. */
    private suspend fun loadToken(): String = tokenMutex.withLock {
        _token.value ?: withContext(Dispatchers.IO) {
            // Not stored: it works until the receiver restarts, which makes another.
            prefs.getString(TOKEN_KEY, null)
                ?: newToken().also { if (!store(it)) logger.e("Can't store the receiver's token") }
        }.also { _token.value = it }
    }

    /**
     * Replaces the token, so computers with the old one are refused from now on; false when it
     * can't be stored, and the old one stays.
     */
    suspend fun renewToken(): Boolean = tokenMutex.withLock {
        val token = newToken()
        // Published in the same block as the commit: a cancelled return can't separate them.
        withContext(Dispatchers.IO) { store(token).also { if (it) _token.value = token } }
    }

    /** False when the token couldn't be written to disk. */
    private fun store(token: String): Boolean = prefs.edit().putString(TOKEN_KEY, token).commit()

    override val version: String = BuildConfig.VERSION_NAME

    override val receiveDir: File
        get() = getReceivedFilesDir()

    override fun isAuthorized(authorization: String?): Boolean {
        val token = _token.value ?: return false
        return MessageDigest.isEqual(
            authorization.orEmpty().encodeToByteArray(), "Bearer $token".encodeToByteArray()
        )
    }

    override fun isReady(): Boolean = !GlobalAppSettings.current.showWelcome

    override fun countPages(file: File): Int = getPdfPageCount(file.path)

    override suspend fun findOrImport(link: DeepLink.Pdf): Pushed {
        val found = deepLinkResolver.get().resolve(link)
        val imported = found is Target.AskToImport
        // Turning the receiver on is the consent a link asks for: a received file is followed. The
        // import runs on the application scope, so a server stopping now doesn't cut it off.
        val target = if (imported) deepLinkResolver.get().import(link) else found
        return Pushed(target, imported)
    }

    override val scope: CoroutineScope get() = appScope

    override suspend fun redraw(path: String, show: Target?, ifCurrent: IfCurrent): Boolean {
        val nextPage = (show as? Target.Editor)?.pageId
        return pageDataManager.get().refreshBackgrounds(setOf(path), nextPage) { publish ->
            // The navigation too, so that a push a later one replaced asks for none.
            ifCurrent {
                publish()
                if (show != null) navRequests.show(show)
            }
        }
    }

    override fun log(message: String) = logger.i(message)

    companion object {
        const val PORT = 8765
        private const val USB_HOST = "127.0.0.1"
        private const val DIRECT_RETRY_MILLIS = 500L
        private val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        /**
         * The subnet size of the network [address] is on, so that only its members are answered:
         * Android accepts packets for [address] on its other networks too. Null while the
         * address isn't on an interface.
         */
        private fun prefixLength(address: InetAddress): Int? = try {
            NetworkInterface.getByInetAddress(address)?.interfaceAddresses
                ?.firstOrNull { it.address == address }?.networkPrefixLength?.toInt()
        } catch (e: SocketException) {
            null
        }

        private const val TOKEN_KEY = "token"

        private fun newToken(): String {
            val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }
}
