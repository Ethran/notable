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
import dagger.hilt.android.qualifiers.ApplicationContext
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

/**
 * Receives PDFs pushed from a computer over HTTP ([pdfReceiver] has the endpoints), so that a
 * script can replace a PDF a notebook observes and turn to a page in one request, with an answer.
 *
 * It runs while the setting is on and Notable is in the foreground, and listens on 127.0.0.1 only:
 * a computer reaches it over USB with `adb forward tcp:8765 tcp:8765`. Any app on the tablet can
 * connect to 127.0.0.1 as well, so every write needs the token.
 */
@Singleton
class PdfReceiver @Inject constructor(
    @param:ApplicationContext private val context: Context,
    // These two are lazy: the receiver is created at app start, before storage access is granted,
    // and they open the database.
    private val deepLinkResolver: dagger.Lazy<DeepLinkResolver>,
    private val pageDataManager: dagger.Lazy<PageDataManager>,
    private val navRequests: NavRequests,
    private val appEventBus: AppEventBus,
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

    /** Held by [serve] until its server has stopped, so the next one binds the port only then. */
    private val serveMutex = Mutex()

    /** Every server's: a push's steps after its rename may outlast the server it came to. */
    private val pushes = Pushes()

    override fun onStart(owner: LifecycleOwner) {
        running?.cancel()
        running = appScope.launch {
            snapshotFlow { GlobalAppSettings.current.receivePdfs }.collectLatest { on ->
                if (on) serveMutex.withLock { serve() }
            }
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        running?.cancel()
    }

    /** Serves until cancelled. */
    private suspend fun serve() {
        loadToken()
        val server = try {
            // Not cancellable: a server started while this was cancelled would be lost, and keep
            // the port. Cancellation is seen by awaitCancellation below, which stops it.
            withContext(NonCancellable + Dispatchers.IO) {
                receiveDir.mkdirs()
                deleteLeftoverParts(receiveDir)
                embeddedServer(CIO, port = PORT, host = "127.0.0.1") { pdfReceiver(this@PdfReceiver, pushes) }
                    .start(wait = false)
            }
        } catch (e: Exception) {
            logger.e("Can't start the PDF receiver", e)
            appEventBus.tryEmit(AppEvent.ActionHint("Can't receive PDFs: ${e.message}", 5000))
            return
        }
        logger.i("Receiving PDFs on port $PORT")
        try {
            awaitCancellation()
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { server.stop(100, 1000) }
            logger.i("Stopped receiving PDFs")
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
        private const val TOKEN_KEY = "token"

        private fun newToken(): String {
            val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }
}
