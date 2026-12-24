package com.ethran.notable.receiver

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
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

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
    // These two are lazy: the receiver is created at app start, before storage access is granted,
    // and they open the database.
    private val deepLinkResolver: dagger.Lazy<DeepLinkResolver>,
    private val pageDataManager: dagger.Lazy<PageDataManager>,
    private val navRequests: NavRequests,
    private val appEventBus: AppEventBus,
    private val secrets: ReceiverSecrets,
    private val direct: DirectGroup,
    @param:ApplicationScope private val appScope: CoroutineScope,
) : DefaultLifecycleObserver, ReceiverHost {
    private val logger = ShipBook.getLogger("PdfReceiver")
    private var running: Job? = null

    // The addresses a listener is up on.
    private val listeningOn = MutableStateFlow<Set<String>>(emptySet())

    // The Direct listener gave up on the group's current address.
    private val cannotListenOnDirect = MutableStateFlow(false)

    /** The Wi-Fi Direct side for the settings: the group's state, and whether it is listened on. */
    val directStatus: StateFlow<DirectState> =
        combine(direct.state, listeningOn, cannotListenOnDirect) { state, listening, cannotListen ->
            when {
                state !is DirectState.Up -> state
                state.address in listening -> DirectState.Receiving(state.address)
                cannotListen -> DirectState.Failed(DirectFailure.CannotListen)
                else -> state
            }
        }.stateIn(appScope, SharingStarted.Eagerly, DirectState.Off)

    /** Every server's: a push's steps after its rename may outlast the server it came to. */
    private val pushes = Pushes()

    override fun onStart(owner: LifecycleOwner) {
        val previous = running
        running = appScope.launch {
            // The listeners of the last start stop first, so that no upload is running while
            // leftovers are deleted below.
            // Not cancellable: a stop and a start right after would otherwise skip the wait.
            withContext(NonCancellable) { previous?.cancelAndJoin() }
            // The defaults have Wi-Fi Direct off, which would remove the group, and the computer
            // would have to join it again.
            snapshotFlow { GlobalAppSettings.loaded }.first { it }
            // Once per start, before the first listener: a listener starting later must not delete
            // the uploads of one already running.
            val receiveDirReady = async(start = CoroutineStart.LAZY) { prepareReceiveDir() }
            launch {
                snapshotFlow { GlobalAppSettings.current.receivePdfs }.collectLatest { wanted ->
                    if (!wanted) return@collectLatest
                    receiveDirReady.await()
                    val error = serve(USB_HOST) { peer -> isInSubnet(peer, LOOPBACK, 8) }
                    logger.e("Can't start the PDF receiver on $USB_HOST", error)
                    appEventBus.tryEmit(AppEvent.ActionHint("Can't receive PDFs: ${error.message}", 5000))
                }
            }
            launch {
                snapshotFlow { wantsDirect() }.collectLatest { wanted ->
                    // Also when off: it finds a group that outlived Notable, and removes it.
                    direct.setEnabled(wanted)
                    if (!wanted) return@collectLatest
                    receiveDirReady.await()
                    serveDirect()
                }
            }
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        running?.cancel()
    }

    private fun wantsDirect() = GlobalAppSettings.current.let {
        it.receivePdfs && it.receiveOverDirect && DirectGroup.isSupported
    }

    private suspend fun prepareReceiveDir() {
        try {
            withContext(Dispatchers.IO) {
                receiveDir.mkdirs()
                deleteLeftoverParts(receiveDir)
            }
        } catch (e: SecurityException) {
            logger.e("Can't prepare the folder for received PDFs", e)
        }
    }

    /** Serves on our Wi-Fi Direct group's address while the group is up. */
    private suspend fun serveDirect() {
        direct.address.collectLatest { address ->
            cannotListenOnDirect.value = false
            val host = address?.hostAddress ?: return@collectLatest
            // Retried: Android reports the group formed shortly before its address can be bound,
            // or read from its interface. No listener while the subnet is unknown, rather than a
            // guess at who is in it. After the first tries the settings say it failed, and it is
            // retried more slowly, until the address changes or the receiver stops.
            var error: Exception? = null
            var tries = 0
            while (true) {
                val prefix = withContext(Dispatchers.IO) { prefixLength(address) }
                if (prefix != null) error = serve(host) { peer -> isInSubnet(peer, address, prefix) }
                if (++tries == DIRECT_BIND_TRIES) {
                    logger.w("Can't receive PDFs on $host: ${error?.message ?: "the address is on no interface"}")
                    cannotListenOnDirect.value = true
                }
                delay(if (tries < DIRECT_BIND_TRIES) DIRECT_RETRY else DIRECT_SLOW_RETRY)
            }
        }
    }

    /**
     * Serves on [host] until cancelled, answering only peers that [isAllowedPeer] accepts. Returns
     * only when it couldn't start: why.
     */
    private suspend fun serve(host: String, isAllowedPeer: (String) -> Boolean): Exception {
        val _ = secrets.loadToken() // requests read secrets.token, which stays null until loaded
        // Kept as soon as it exists, and stopped on every way out: a start that fails leaves the
        // application and its shutdown hook behind, and withContext throws away the server it
        // started if this was cancelled meanwhile.
        var server: EmbeddedServer<*, *>? = null
        try {
            try {
                // Not cancellable: a start cut off halfway could keep the port.
                withContext(NonCancellable + Dispatchers.IO) {
                    // reuseAddress: connections of a computer that left the Wi-Fi Direct group
                    // without closing them (it went to sleep) stay in CLOSING until the tablet
                    // restarts, and would keep the next listener on that address from binding.
                    embeddedServer(
                        CIO,
                        configure = {
                            connector { this.host = host; port = PORT }
                            reuseAddress = true
                        }
                    ) { pdfReceiver(this@PdfReceiver, pushes, isAllowedPeer) }
                        .also { server = it }
                        .start(wait = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return e
            }
            logger.i("Receiving PDFs on $host:$PORT")
            listeningOn.update { it + host }
            awaitCancellation()
        } finally {
            listeningOn.update { it - host }
            server?.let {
                withContext(NonCancellable + Dispatchers.IO) { it.stop(100, 1000) }
                logger.i("Stopped the PDF receiver on $host")
            }
        }
    }

    override val version: String = BuildConfig.VERSION_NAME

    override val receiveDir: File
        get() = getReceivedFilesDir()

    override fun isAuthorized(authorization: String?): Boolean {
        val token = secrets.token.value ?: return false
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

    override suspend fun redraw(path: String, show: Target?, ifCurrent: IfCurrent): Redrawn {
        val rendered = try {
            pageDataManager.get().refreshReceivedBackground(path, (show as? Target.Editor)?.pageId, ifCurrent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.e("Redrawing $path failed", e)
            false
        }
        // Asked for even if a render failed: the push asked for it, and the answer says what failed.
        val current = ifCurrent { if (show != null) navRequests.show(show) }
        return when {
            !current -> Redrawn.SUPERSEDED
            !rendered -> Redrawn.NOT_RENDERED
            else -> Redrawn.UPDATED
        }
    }

    override fun log(message: String) = logger.i(message)

    companion object {
        const val PORT = 8765
        private const val USB_HOST = "127.0.0.1"
        private val DIRECT_RETRY = 500.milliseconds
        private const val DIRECT_BIND_TRIES = 10
        private val DIRECT_SLOW_RETRY = 5.seconds
        private val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        /**
         * The subnet size of the network [address] is on, so that only its members are answered:
         * Android accepts packets for [address] on its other networks too. Null while the
         * address isn't on an interface.
         */
        private fun prefixLength(address: InetAddress): Int? = try {
            NetworkInterface.getByInetAddress(address)?.interfaceAddresses
                ?.firstOrNull { it.address == address }?.networkPrefixLength?.toInt()
        } catch (_: SocketException) {
            null
        }
    }
}
