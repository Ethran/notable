package com.ethran.notable.receiver

import com.ethran.notable.navigation.DeepLink
import com.ethran.notable.navigation.DeepLinkResolver.Target
import com.ethran.notable.navigation.parsePage
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.contentLength
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveStream
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.utils.io.discard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.UnknownHostException

/** What the receiver needs from the app, so that its HTTP side can be tested on the JVM. */
interface ReceiverHost {
    val version: String
    val receiveDir: File
    fun isAuthorized(authorization: String?): Boolean

    /** False until setup is finished; links are ignored until then. */
    fun isReady(): Boolean
    fun countPages(file: File): Int

    /**
     * Finds the notebook observing [link]'s file, importing the file as a notebook that observes it
     * if there is none, and shows it when [link] asks for a page or the notebook is new. A notebook
     * that observes the file redraws it on its own, as for any change to the file.
     */
    suspend fun open(link: DeepLink.Pdf): Pushed
    fun log(message: String)
}

/** What a push did: [target] is its notebook, which this push created if [imported]. */
data class Pushed(val target: Target, val imported: Boolean = false)

/**
 * The receiver's endpoints. Like links, an endpoint's meaning never changes: something new comes
 * as a new endpoint, or as an optional parameter, which older versions ignore.
 *
 * - `GET /`: `Notable <version>`, without a token, to tell "receiver off" from "wrong token".
 * - `PUT /pdf?name=<file name>[&page=N]` with `Authorization: Bearer <token>` and the PDF as the
 *   body: writes it as `<receive folder>/<name>` and redraws the notebook that observes it. The
 *   first push of a name imports it as such a notebook. A push moves the user only to show a new
 *   notebook, or to page N of the PDF when it gives `page`. Answers a status code, which scripts
 *   act on, and one line for a person.
 */
fun Application.pdfReceiver(host: ReceiverHost, isAllowedPeer: (String) -> Boolean = { true }) {
    // Before every route, GET / included: a listener bound to one address still gets packets sent
    // to that address over the tablet's other networks.
    intercept(ApplicationCallPipeline.Plugins) {
        val peer = call.request.local.remoteAddress
        if (!isAllowedPeer(peer)) {
            host.log("Refused a request from $peer")
            call.response.header(HttpHeaders.Connection, "close")
            call.respondText("Not from Notable's network\n", status = HttpStatusCode.Forbidden)
            finish()
        }
    }
    routing {
        get("/") { call.respondText("Notable ${host.version}\n") }

        put("/pdf") {
            val started = System.nanoTime()
            suspend fun reply(status: HttpStatusCode, text: String) {
                val ms = (System.nanoTime() - started) / 1_000_000
                host.log("PUT /pdf: ${status.value} $text ($ms ms)")
                call.respondText("$text\n", status = status)
            }

            // Read before answering, so the client sees the answer and not a reset connection. For
            // a short while only: a sender that stalls, e.g. without the token, gets it at once.
            suspend fun refuse(status: HttpStatusCode, text: String) {
                withTimeoutOrNull(REFUSE_DRAIN_MILLIS) { call.receiveChannel().discard(MAX_PDF_BYTES) }
                    ?: call.response.header(HttpHeaders.Connection, "close")
                reply(status, text)
            }

            if (!host.isAuthorized(call.request.header(HttpHeaders.Authorization)))
                return@put refuse(HttpStatusCode.Unauthorized, "Wrong or missing token")
            // Each at most once: two names or pages would leave a doubt about what was meant.
            if (listOf("name", "page").any { (call.request.queryParameters.getAll(it)?.size ?: 0) > 1 })
                return@put refuse(HttpStatusCode.BadRequest, "Give name and page at most once")
            val name = call.request.queryParameters["name"]
            if (name == null || !isAllowedName(name))
                return@put refuse(HttpStatusCode.BadRequest, "Give name=<file name>.pdf, without a path")
            val pageGiven = call.request.queryParameters["page"]
            val page = parsePage(pageGiven)
            if (pageGiven != null && page == null)
                return@put refuse(HttpStatusCode.BadRequest, "page must be a number from 1")
            val length = call.request.contentLength()
                ?: return@put reply(HttpStatusCode.LengthRequired, "Content-Length is required")
            if (length > MAX_PDF_BYTES)
                return@put reply(HttpStatusCode.PayloadTooLarge, "Larger than ${MAX_PDF_BYTES shr 20} MB")
            if (!host.isReady())
                return@put refuse(HttpStatusCode.ServiceUnavailable, "Finish setting up Notable on the tablet first")

            val target = File(host.receiveDir, name)
            val written = withContext(Dispatchers.IO) {
                call.receiveStream().use { body ->
                    writeReceivedPdf(body, length, target, host::countPages).also {
                        // Refused partway: read the rest, so the client sees the answer.
                        if (it == WriteResult.NotPdf || it is WriteResult.Failed) body.skipRest()
                    }
                }
            }
            val (status, text) = refusalFor(written)
                ?: responseFor(host.openWritten(DeepLink.Pdf(target.path, page)), page)
            reply(status, text)
        }

        route("{...}") {
            handle {
                call.respondText(
                    "Unknown request; this Notable may be older than your tool\n",
                    status = HttpStatusCode.NotFound
                )
            }
        }
    }
}

/**
 * [ReceiverHost.open] for a file already written: a failure is a 202, as a 500 would deny the
 * write.
 */
private suspend fun ReceiverHost.openWritten(link: DeepLink.Pdf): Pushed = try {
    open(link)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    log("Opening ${link.path} failed: $e")
    Pushed(Target.Failed(e.message ?: e.toString()))
}

/** The answer to an upload that was not written; null when it was. */
internal fun refusalFor(result: WriteResult): Pair<HttpStatusCode, String>? = when (result) {
    WriteResult.Written -> null
    WriteResult.NotPdf -> HttpStatusCode.UnsupportedMediaType to "Not a PDF"
    WriteResult.WrongLength ->
        HttpStatusCode.BadRequest to "The upload isn't as long as its Content-Length; the old file is kept"
    WriteResult.Unreadable -> HttpStatusCode.UnprocessableEntity to "Not a readable PDF; the old one is kept"
    is WriteResult.Failed ->
        HttpStatusCode.InternalServerError to "Writing failed, the old file is kept: ${result.error.message}"
}

/**
 * The answer to a PDF that was written: 200 when a notebook observes it, so that it shows the new
 * version; 202 when none does.
 */
internal fun responseFor(pushed: Pushed, page: Int?): Pair<HttpStatusCode, String> =
    when (val target = pushed.target) {
        is Target.Editor, is Target.Pages -> HttpStatusCode.OK to when {
            pushed.imported -> "Imported as a new notebook, which follows the file"
            target is Target.Editor && target.note != null -> "Updated; ${target.note}"
            page != null -> "Updated, at page $page"
            else -> "Updated"
        }

        is Target.AskToImport -> HttpStatusCode.Accepted to "Written; no notebook follows it"
        is Target.Failed -> HttpStatusCode.Accepted to "Written; no notebook follows it: ${target.message}"
    }

/**
 * Reads what is left of a body that is refused, so the client sees the answer, not a reset; at most
 * [MAX_PDF_BYTES], as a chunked body need not end where its length said.
 */
private fun InputStream.skipRest() {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (total < MAX_PDF_BYTES) {
        val read = read(buffer, 0, minOf(buffer.size.toLong(), MAX_PDF_BYTES - total).toInt())
        if (read < 0) break
        total += read
    }
}

/**
 * Whether [peer], a numeric address, is in [network]/[prefix]. False for anything else, a prefix
 * of 0 included, and never a DNS lookup.
 */
internal fun isInSubnet(peer: String, network: InetAddress, prefix: Int): Boolean {
    val numeric = peer.isNotEmpty() && (peer.all { it.isDigit() || it == '.' } ||
            (':' in peer && peer.all { it.isDigit() || it in "abcdefABCDEF.:" }))
    if (!numeric) return false
    val a = try {
        InetAddress.getByName(peer).address
    } catch (e: UnknownHostException) {
        return false
    }
    val b = network.address
    // Not 0: a zero-length prefix would match every address.
    if (a.size != b.size || prefix !in 1..a.size * 8) return false
    for (bit in 0 until prefix) {
        val mask = 0x80 ushr (bit % 8)
        if ((a[bit / 8].toInt() and mask) != (b[bit / 8].toInt() and mask)) return false
    }
    return true
}

/** How long a refused request's body is read before the answer goes out anyway. */
private const val REFUSE_DRAIN_MILLIS = 2_000L
