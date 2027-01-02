package com.ethran.notable.receiver

import com.ethran.notable.navigation.DeepLink
import com.ethran.notable.navigation.DeepLinkResolver.Target
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

class ReceiverRoutesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val pdf = "%PDF-1.5 a page".encodeToByteArray()

    private inner class FakeHost : ReceiverHost {
        override val version = "1.2.3"
        override val receiveDir: File get() = folder.root
        var ready = true
        var pushed = Pushed(Target.Editor("p-1", "b-1"))
        var findFails = false
        var findTarget: (DeepLink.Pdf) -> Pushed = { pushed }

        /** The links whose notebook was looked up, in order. */
        val found = CopyOnWriteArrayList<DeepLink.Pdf>()
        var beforeFind: suspend (DeepLink.Pdf) -> Unit = {}

        /** The files redrawn, with what was shown, in order; not those a later push replaced. */
        val redrawn = CopyOnWriteArrayList<Pair<String, Target?>>()
        var beforeRedraw: suspend (String) -> Unit = {}

        /** The calls to [redraw] that have returned, also those a later push replaced. */
        val redrawsEnded = AtomicInteger()
        var renderFails = false

        override fun isAuthorized(authorization: String?) = authorization == "Bearer t0ken"
        override fun isReady() = ready
        override fun countPages(file: File) = 1
        override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        override suspend fun findOrImport(link: DeepLink.Pdf): Pushed {
            found += link
            beforeFind(link)
            if (findFails) throw IllegalStateException("database is locked")
            return findTarget(link)
        }

        override suspend fun redraw(path: String, show: Target?, ifCurrent: IfCurrent): Redrawn {
            beforeRedraw(path)
            val current = ifCurrent { redrawn += path to show }
            redrawsEnded.incrementAndGet()
            return when {
                !current -> Redrawn.SUPERSEDED
                renderFails -> Redrawn.NOT_RENDERED
                else -> Redrawn.UPDATED
            }
        }
        override fun log(message: String) = Unit
    }

    private fun receiver(
        host: FakeHost = FakeHost(),
        pushes: Pushes = Pushes(),
        test: suspend ApplicationTestBuilder.() -> Unit,
    ) = testApplication {
        application { pdfReceiver(host, pushes) { true } }
        test()
    }

    private suspend fun ApplicationTestBuilder.push(
        query: String, body: ByteArray = pdf, token: String = "t0ken"
    ): HttpResponse = client.put("/pdf?$query") {
        header(HttpHeaders.Authorization, "Bearer $token")
        setBody(body)
    }

    private fun received() = folder.root.list()!!.toSet()

    private fun contentOf(name: String) = File(folder.root, name).takeIf { it.exists() }?.readBytes()

    @Test
    fun healthCheck_needsNoToken() = receiver {
        val response = client.get("/")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("Notable 1.2.3\n", response.bodyAsText())
    }

    @Test
    fun aPeerOutsideTheNetwork_isRefusedBeforeAnyRoute() {
        val host = FakeHost()
        testApplication {
            application { pdfReceiver(host, Pushes()) { false } }
            assertEquals(HttpStatusCode.Forbidden, client.get("/").status)
            assertEquals(HttpStatusCode.Forbidden, push("name=a.pdf").status)
        }
        assertTrue(received().isEmpty())
        assertTrue(host.found.isEmpty())
    }

    @Test
    fun aRepeatedNameOrPage_isRefused() {
        val host = FakeHost()
        receiver(host) {
            assertEquals(HttpStatusCode.BadRequest, push("name=a.pdf&name=b.pdf").status)
            assertEquals(HttpStatusCode.BadRequest, push("name=a.pdf&page=1&page=2").status)
        }
        assertTrue(received().isEmpty())
        assertTrue(host.found.isEmpty())
        assertTrue(host.redrawn.isEmpty())
    }

    @Test
    fun isInSubnet_matchesOnlyNumericAddressesInTheNetwork() {
        val group = java.net.InetAddress.getByName("192.168.49.1")
        assertTrue(isInSubnet("192.168.49.117", group, 24))
        assertTrue(isInSubnet("::ffff:192.168.49.117", group, 24))
        assertFalse(isInSubnet("172.27.192.85", group, 24))
        assertFalse(isInSubnet("192.168.50.1", group, 24))
        assertFalse(isInSubnet("fe80::1", group, 24))
        assertFalse(isInSubnet("localhost", group, 24))
        assertFalse(isInSubnet("", group, 24))
        assertFalse(isInSubnet("172.27.192.85", group, 0))
        assertFalse(isInSubnet("192.168.49.117", group, 33))
        val loopback = java.net.InetAddress.getByName("127.0.0.1")
        assertTrue(isInSubnet("127.0.0.1", loopback, 8))
        assertFalse(isInSubnet("192.168.49.117", loopback, 8))
    }

    @Test
    fun aPush_writesTheFile_andOpensItLikeALink() {
        val host = FakeHost()
        receiver(host) {
            // What `curl --url-query "name=ADE ż+x changes.pdf"` sends.
            val response = push("name=ADE+%c5%bc%2bx+changes.pdf&page=3")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("Updated, at page 3\n", response.bodyAsText())
        }
        val file = File(folder.root, "ADE ż+x changes.pdf")
        assertTrue(pdf.contentEquals(file.readBytes()))
        assertEquals(listOf(DeepLink.Pdf(file.path, page = 3)), host.found)
        assertEquals(listOf(file.path to host.pushed.target), host.redrawn)
    }

    @Test
    fun aPush_movesTheUserOnlyToAPageAskedFor_orToANewNotebook() {
        val notebook = Target.Editor("p-1", "b-1")
        val cases = listOf(
            Triple("name=a.pdf", false, null),
            Triple("name=a.pdf&page=2", false, notebook),
            Triple("name=a.pdf", true, notebook),
        )
        for ([query, imported, shown] in cases) {
            val host = FakeHost().apply { pushed = Pushed(notebook, imported) }
            receiver(host) { assertEquals(HttpStatusCode.OK, push(query).status) }
            assertEquals("$query, imported: $imported", listOf(File(folder.root, "a.pdf").path to shown), host.redrawn)
        }
    }

    @Test
    fun refusedPushes_writeNothing() {
        val host = FakeHost()
        receiver(host) {
            assertEquals(HttpStatusCode.Unauthorized, push("name=a.pdf", token = "wrong").status)
            assertEquals(HttpStatusCode.BadRequest, push("page=2").status)
            for (name in listOf("..%2Fa.pdf", ".a.pdf", "a.txt", "%2Fsdcard%2Fa.pdf"))
                assertEquals(name, HttpStatusCode.BadRequest, push("name=$name").status)
            for (page in listOf("0", "-1", "two", ""))
                assertEquals(page, HttpStatusCode.BadRequest, push("name=a.pdf&page=$page").status)
            assertEquals(HttpStatusCode.UnsupportedMediaType, push("name=a.pdf", body = "<html>".encodeToByteArray()).status)
            host.ready = false
            assertEquals(HttpStatusCode.ServiceUnavailable, push("name=a.pdf").status)
        }
        assertEquals(emptySet<String>(), received())
        assertEquals(emptyList<DeepLink.Pdf>(), host.found)
        assertTrue(host.redrawn.isEmpty())
    }

    @Test
    fun aBodyWithoutLength_isRefused() = receiver {
        val response = client.put("/pdf?name=a.pdf") {
            header(HttpHeaders.Authorization, "Bearer t0ken")
            setBody(object : OutgoingContent.WriteChannelContent() {
                override suspend fun writeTo(channel: ByteWriteChannel) = channel.writeFully(pdf)
            })
        }
        assertEquals(HttpStatusCode.LengthRequired, response.status)
        assertFalse(File(folder.root, "a.pdf").exists())
    }

    @Test
    fun theAnswer_saysWhetherANotebookFollowsTheFile() {
        val cases = listOf(
            Pushed(Target.Editor("p-1", "b-1")) to HttpStatusCode.OK,
            Pushed(Target.Editor("p-1", "b-1"), imported = true) to HttpStatusCode.OK,
            Pushed(Target.Editor("p-1", "b-1", note = "X has 2 pages")) to HttpStatusCode.OK,
            Pushed(Target.Pages("b-1")) to HttpStatusCode.OK,
            Pushed(Target.Failed("Import failed: no pages"), imported = true) to HttpStatusCode.Accepted,
            Pushed(Target.AskToImport(DeepLink.Pdf("/x.pdf"), isReceived = false)) to HttpStatusCode.Accepted,
        )
        for ([pushed, status] in cases) {
            val host = FakeHost().apply { this.pushed = pushed }
            receiver(host) { assertEquals(pushed.toString(), status, push("name=a.pdf").status) }
        }
    }

    @Test(timeout = 10_000)
    fun anEarlierPushThatEndsLater_changesNothing() {
        val host = FakeHost()
        val earlier = "%PDF-1.5 earlier, and longer".encodeToByteArray()
        val later = "%PDF-1.5 later".encodeToByteArray()
        val rest = CompletableDeferred<Unit>()
        receiver(host) {
            coroutineScope {
                // Still being received when the later push arrives and ends.
                val first = async {
                    client.put("/pdf?name=a.pdf&page=1") {
                        header(HttpHeaders.Authorization, "Bearer t0ken")
                        setBody(object : OutgoingContent.WriteChannelContent() {
                            override val contentLength = earlier.size.toLong()
                            override suspend fun writeTo(channel: ByteWriteChannel) {
                                channel.writeFully(earlier, 0, 5)
                                channel.flush()
                                rest.await()
                                channel.writeFully(earlier, 5, earlier.size)
                            }
                        })
                    }
                }
                while (received().none { it.endsWith(".part") }) delay(10.milliseconds)
                assertEquals(HttpStatusCode.OK, push("name=a.pdf&page=2", body = later).status)
                rest.complete(Unit)
                assertEquals(HttpStatusCode.Conflict, first.await().status)
            }
        }
        assertTrue(later.contentEquals(File(folder.root, "a.pdf").readBytes()))
        assertEquals(listOf(2), host.found.map { it.page })
        assertEquals(1, host.redrawn.size)
    }

    @Test(timeout = 10_000)
    fun anEarlierPushReplacedBeforeItOpens_doesntShowItsPage() {
        val host = FakeHost()
        val earlier = "%PDF-1.5 earlier".encodeToByteArray()
        val later = "%PDF-1.5 later".encodeToByteArray()
        val otherOpened = CompletableDeferred<Unit>()
        host.beforeFind = { if (it.path.endsWith("other.pdf")) otherOpened.await() }
        receiver(host) {
            coroutineScope {
                // While another push opens, both pushes of a.pdf rename and then wait to open.
                val other = async { push("name=other.pdf") }
                while (host.found.isEmpty()) delay(10.milliseconds)
                val first = async { push("name=a.pdf&page=1", body = earlier) }
                while (!earlier.contentEquals(contentOf("a.pdf"))) delay(10.milliseconds)
                val second = async { push("name=a.pdf&page=2", body = later) }
                while (!later.contentEquals(contentOf("a.pdf"))) delay(10.milliseconds)
                otherOpened.complete(Unit)
                assertEquals(HttpStatusCode.OK, other.await().status)
                assertEquals(HttpStatusCode.Conflict, first.await().status)
                assertEquals(HttpStatusCode.OK, second.await().status)
            }
        }
        assertEquals(listOf(null, 2), host.found.map { it.page })
        val a = File(folder.root, "a.pdf").path
        assertEquals(listOf(File(folder.root, "other.pdf").path to null, a to host.pushed.target), host.redrawn)
    }

    @Test(timeout = 10_000)
    fun anEarlierPushReplacedWhileItRedraws_showsNothing() {
        val host = FakeHost().apply {
            findTarget = { Pushed(Target.Editor("p-${it.page}", "b-1")) }
        }
        val earlier = "%PDF-1.5 earlier".encodeToByteArray()
        val later = "%PDF-1.5 later".encodeToByteArray()
        val firstRedrawing = CompletableDeferred<Unit>()
        val laterRenamed = CompletableDeferred<Unit>()
        // The first redraw waits, as a render does, until the later push has renamed.
        host.beforeRedraw = { if (firstRedrawing.complete(Unit)) laterRenamed.await() }
        receiver(host) {
            coroutineScope {
                val first = async { push("name=a.pdf&page=1", body = earlier) }
                firstRedrawing.await()
                val second = async { push("name=a.pdf&page=2", body = later) }
                while (!later.contentEquals(contentOf("a.pdf"))) delay(10.milliseconds)
                laterRenamed.complete(Unit)
                assertEquals(HttpStatusCode.Conflict, first.await().status)
                assertEquals(HttpStatusCode.OK, second.await().status)
            }
        }
        assertEquals(listOf(1, 2), host.found.map { it.page })
        val file = File(folder.root, "a.pdf")
        assertTrue(later.contentEquals(file.readBytes()))
        assertEquals(listOf(file.path to Target.Editor("p-2", "b-1")), host.redrawn)
    }

    @Test(timeout = 10_000)
    fun aPushWhoseRequestIsCancelledAfterItsRename_isRedrawnAllTheSame() {
        val host = FakeHost()
        val calls = CopyOnWriteArrayList<Job>()
        val finding = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        host.beforeFind = { finding.complete(Unit); cancelled.await() }
        testApplication {
            application {
                intercept(ApplicationCallPipeline.Plugins) { calls += coroutineContext.job }
                pdfReceiver(host, Pushes()) { true }
            }
            coroutineScope {
                val request = async { runCatching { push("name=a.pdf&page=2") } }
                finding.await()
                // The server's side of the request, as when the client goes away or the server stops.
                calls.single().cancel()
                cancelled.complete(Unit)
                while (host.redrawn.isEmpty()) delay(10.milliseconds)
                request.cancel()
            }
        }
        assertEquals(listOf(File(folder.root, "a.pdf").path to host.pushed.target), host.redrawn)
    }

    @Test(timeout = 10_000)
    fun aPushToTheNextServer_isOrderedAfterOneStillRedrawingFromTheLast() {
        val host = FakeHost()
        val pushes = Pushes()
        val earlier = "%PDF-1.5 earlier".encodeToByteArray()
        val later = "%PDF-1.5 later".encodeToByteArray()
        val calls = CopyOnWriteArrayList<Job>()
        val firstRedrawing = CompletableDeferred<Unit>()
        val laterRenamed = CompletableDeferred<Unit>()
        host.beforeRedraw = { if (firstRedrawing.complete(Unit)) laterRenamed.await() }
        testApplication {
            application {
                intercept(ApplicationCallPipeline.Plugins) { calls += coroutineContext.job }
                pdfReceiver(host, pushes) { true }
            }
            coroutineScope {
                val request = async { runCatching { push("name=a.pdf&page=1", body = earlier) } }
                firstRedrawing.await()
                // The server stops while the push redraws.
                calls.single().cancel()
                request.cancel()
            }
        }
        receiver(host, pushes) {
            coroutineScope {
                val second = async { push("name=a.pdf&page=2", body = later) }
                while (!later.contentEquals(contentOf("a.pdf"))) delay(10.milliseconds)
                laterRenamed.complete(Unit)
                assertEquals(HttpStatusCode.OK, second.await().status)
                // Also the first push's redraw, which a later push replaced.
                while (host.redrawsEnded.get() < 2) delay(10.milliseconds)
            }
        }
        assertEquals(listOf(1, 2), host.found.map { it.page })
        assertEquals(listOf(File(folder.root, "a.pdf").path to host.pushed.target), host.redrawn)
    }

    @Test
    fun aFailureAfterTheWrite_saysTheFileIsWritten_andRedrawsIt() {
        val host = FakeHost().apply { findFails = true }
        receiver(host) {
            val response = push("name=a.pdf")
            assertEquals(HttpStatusCode.Accepted, response.status)
            assertTrue(response.bodyAsText(), response.bodyAsText().contains("database is locked"))
        }
        val file = File(folder.root, "a.pdf")
        assertTrue(pdf.contentEquals(file.readBytes()))
        assertEquals(listOf(file.path to null), host.redrawn)
    }

    @Test
    fun aPushWithARenderFailure_isStillWritten() {
        for (throws in listOf(false, true)) {
            val host = FakeHost().apply {
                renderFails = true
                if (throws) beforeRedraw = { throw IllegalStateException("renderer gone") }
            }
            receiver(host) {
                val response = push("name=a.pdf&page=2")
                assertEquals(HttpStatusCode.Accepted, response.status)
                assertEquals("Written, but it couldn't be rendered\n", response.bodyAsText())
            }
            val file = File(folder.root, "a.pdf")
            assertTrue(pdf.contentEquals(file.readBytes()))
        }
    }

    @Test
    fun unknownRequests_sayTheToolMayBeNewer() = receiver {
        for (response in listOf(client.get("/events"), client.put("/") { setBody(pdf) })) {
            assertEquals(HttpStatusCode.NotFound, response.status)
            assertTrue(response.bodyAsText().contains("older than your tool"))
        }
    }
}
