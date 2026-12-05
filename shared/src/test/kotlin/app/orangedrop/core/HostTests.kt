package app.orangedrop.core

import java.io.File
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Pretends the machine is on a Wi-Fi network whose address is loopback, so real sockets can be used in CI. */
private class LoopbackProbe(var address: String? = "127.0.0.1", var present: Boolean = true) : LanProbe {
    override fun bestAddress(): String? = address
    override fun isPresent(ip: String): Boolean = present
}

private class HttpResult(val code: Int, val headers: Map<String?, List<String>>, val body: ByteArray)

private fun httpGet(url: String, cookie: String? = null, range: String? = null): HttpResult {
    val conn = URL(url).openConnection() as HttpURLConnection
    conn.instanceFollowRedirects = false
    conn.connectTimeout = 3_000
    conn.readTimeout = 5_000
    if (cookie != null) conn.setRequestProperty("Cookie", cookie)
    if (range != null) conn.setRequestProperty("Range", range)
    val code = conn.responseCode
    val stream = if (code >= 400) conn.errorStream else conn.inputStream
    val body = stream?.use { it.readBytes() } ?: ByteArray(0)
    return HttpResult(code, conn.headerFields, body)
}

private suspend fun waitFor(timeoutMs: Long = 5_000, condition: () -> Boolean) {
    withTimeout(timeoutMs) { while (!condition()) delay(20) }
}

/** Real CIO server on a real socket, driven through java.net — the closest thing to a browser we have in CI. */
class OrangeServerEndToEndTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir = newTempDir("od-e2e")

    @AfterTest fun cleanup() {
        scope.cancel()
        dir.deleteRecursively()
    }

    @Test fun serverStartsServesFilesAndStops() = runBlocking<Unit> {
        val bytes = ByteArray(8_000) { (it % 199).toByte() }
        val file = File(dir, "video.bin").apply { writeBytes(bytes) }
        val server = OrangeServer(ServerConfig(port = 0), scope, lan = LoopbackProbe())
        server.shares.add(JavaFileSource(file))

        val status = server.start()
        assertEquals(ServerPhase.RUNNING, status.phase)
        val port = assertNotNull(status.port)
        assertTrue(port > 0)
        assertEquals("http://127.0.0.1:$port", status.url)
        assertTrue(Regex("^\\d{6}$").matches(status.pin.orEmpty()))

        // page is public, API is not
        assertEquals(200, httpGet("${status.url}/").code)
        assertEquals(401, httpGet("${status.url}/api/state").code)

        // QR link signs the browser in
        val join = httpGet(status.joinUrl!!)
        assertEquals(302, join.code)
        val cookie = join.headers["Set-Cookie"].orEmpty().first().substringBefore(';')

        val state = httpGet("${status.url}/api/state", cookie)
        assertEquals(200, state.code)
        assertTrue(String(state.body).contains("video.bin"))

        val id = server.shares.files.value.single().id
        val full = httpGet("${status.url}/api/files/$id", cookie)
        assertEquals(200, full.code)
        assertContentEquals(bytes, full.body)

        val part = httpGet("${status.url}/api/files/$id", cookie, range = "bytes=100-199")
        assertEquals(206, part.code)
        assertContentEquals(bytes.copyOfRange(100, 200), part.body)

        waitFor { server.tracker.history.value.size >= 2 }

        server.stop()
        assertEquals(ServerPhase.STOPPED, server.status.value.phase)
        assertFailsWith<ConnectException> { httpGet("${status.url}/") }
    }

    @Test fun startingWithoutNetworkFailsCleanly() = runBlocking<Unit> {
        val server = OrangeServer(ServerConfig(port = 0), scope, lan = LoopbackProbe(address = null))
        assertFailsWith<ServerStartException.NoNetwork> { server.start() }
        assertEquals(ServerPhase.STOPPED, server.status.value.phase)
    }

    @Test fun losingTheNetworkStopsTheServer() = runBlocking<Unit> {
        val probe = LoopbackProbe()
        val server = OrangeServer(ServerConfig(port = 0), scope, lan = probe)
        server.start()
        probe.present = false
        waitFor(timeoutMs = 8_000) { server.status.value.phase == ServerPhase.STOPPED }
        assertEquals(StopReason.NETWORK_LOST, server.status.value.lastStopReason)
    }
}

class HostCoordinatorTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir = newTempDir("od-host")
    private val saveDir = File(dir, "incoming")

    @AfterTest fun cleanup() {
        scope.cancel()
        dir.deleteRecursively()
    }

    private fun coordinator(probe: LanProbe = LoopbackProbe(), onReceived: suspend (ReceivedFile) -> Unit = {}) =
        HostCoordinator(
            scope = scope,
            initialSettings = HostSettings(port = 0, idleMinutes = 15, saveDir = saveDir),
            lan = probe,
            onFileReceived = onReceived,
        )

    @Test fun sendSessionExposesFilesAndStopsCleanly() = runBlocking<Unit> {
        val file = File(dir, "a.txt").apply { writeText("hello") }
        val host = coordinator()
        assertTrue(host.start(HostMode.SEND, listOf(JavaFileSource(file))))
        waitFor { host.snapshot.value.files.size == 1 }
        val snap = host.snapshot.value
        assertEquals(ServerPhase.RUNNING, snap.phase)
        assertEquals(HostMode.SEND, snap.mode)
        assertNotNull(snap.status.joinUrl)

        host.removeFile(snap.files.single().id)
        waitFor { host.snapshot.value.files.isEmpty() }

        host.stop()
        assertEquals(ServerPhase.STOPPED, host.snapshot.value.phase)
        assertEquals(null, host.snapshot.value.mode)
        host.close()
    }

    @Test fun missingNetworkProducesANotice() = runBlocking<Unit> {
        val host = coordinator(LoopbackProbe(address = null))
        assertEquals(false, host.start(HostMode.SEND, emptyList()))
        val snap = host.snapshot.value
        assertEquals(ServerPhase.STOPPED, snap.phase)
        assertTrue(snap.notice.orEmpty().contains("Wi-Fi"))
        host.dismissNotice()
        assertEquals(null, host.snapshot.value.notice)
        host.close()
    }

    @Test fun secondStartWhileRunningIsRejected() = runBlocking<Unit> {
        val host = coordinator()
        assertTrue(host.start(HostMode.SEND, emptyList()))
        assertEquals(false, host.start(HostMode.SEND, emptyList()))
        host.stop()
        host.close()
    }

    @Test fun receiveSessionSavesUploadsAndReportsThem() = runBlocking<Unit> {
        val received = mutableListOf<ReceivedFile>()
        val host = coordinator(onReceived = { received += it })
        assertTrue(host.start(HostMode.RECEIVE))
        val status = host.snapshot.value.status
        val cookie = httpGet(status.joinUrl!!).headers["Set-Cookie"].orEmpty().first().substringBefore(';')

        val conn = URL("${status.url}/api/upload?name=Trip%2Fa.txt").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Cookie", cookie)
        conn.setRequestProperty("X-OrangeDrop", "1")
        conn.setFixedLengthStreamingMode(5)
        conn.outputStream.use { it.write("hello".toByteArray()) }
        assertEquals(201, conn.responseCode)

        waitFor { received.isNotEmpty() }
        assertEquals("Trip/a.txt", received.single().relativePath)
        assertEquals("hello", File(saveDir, "Trip/a.txt").readText())
        assertTrue(host.snapshot.value.history.any { it.direction == TransferDirection.UPLOAD })

        host.stop()
        // history survives the end of the session
        assertTrue(host.snapshot.value.history.isNotEmpty())
        host.close()
    }

    @Test fun settingsAreClampedAndPersisted() {
        var saved: HostSettings? = null
        val host = HostCoordinator(scope, HostSettings(saveDir = saveDir), persistSettings = { saved = it }, lan = LoopbackProbe())
        host.updateSettings(port = 99_999, idleMinutes = -5)
        assertEquals(65535, host.snapshot.value.settings.port)
        assertEquals(0, host.snapshot.value.settings.idleMinutes)
        assertEquals(host.snapshot.value.settings, saved)
        host.close()
    }
}

class QrEncoderTest {
    @Test fun producesASquareMatrixWithFinderPattern() {
        val m = QrEncoder.encode("http://192.168.1.23:8080/j/abcdefghijklmnopqrstuvwxyz0123456789")
        assertTrue(m.size >= 21)
        assertTrue(m.all { it.size == m.size })
        assertTrue(m[0][0] && m[0][6] && m[6][0]) // corners of the top-left finder pattern
        assertTrue(!m[1][1])
    }
}

class RemoteAddressTest {
    @Test fun acceptsCommonForms() {
        assertEquals(RemoteTarget("192.168.1.23", 80, null, portExplicit = false), RemoteAddress.parse("192.168.1.23"))
        assertEquals(RemoteTarget("192.168.1.23", 9000, null), RemoteAddress.parse(" 192.168.1.23:9000 "))
        assertEquals(RemoteTarget("10.0.0.5", 8080, null), RemoteAddress.parse("http://10.0.0.5:8080/"))
        assertEquals(RemoteTarget("127.0.0.1", 1234, null), RemoteAddress.parse("127.0.0.1:1234"))
    }

    @Test fun readsTheTokenFromAJoinLink() {
        val token = "abcdefghijklmnopqrstuvwxyz012345"
        val target = RemoteAddress.parse("http://192.168.1.23:8080/j/$token")
        assertEquals(RemoteTarget("192.168.1.23", 8080, token), target)
        assertEquals(null, RemoteAddress.parse("http://192.168.1.23:8080/j/short"))
    }

    @Test fun rejectsPublicHostsBadPortsAndHttps() {
        for (raw in listOf("", "   ", "8.8.8.8:80", "example.com", "https://192.168.1.2:8080", "192.168.1.2:0",
            "192.168.1.2:99999", "192.168.1.2:abc", "[::1]:8080", "fe80::1")) {
            assertEquals(null, RemoteAddress.parse(raw), raw)
        }
    }
}

class RemoteClientTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir = newTempDir("od-remote")

    @AfterTest fun cleanup() {
        scope.cancel()
        dir.deleteRecursively()
    }

    private suspend fun startHost(bytes: ByteArray): OrangeServer {
        val file = File(dir, "src.bin").apply { writeBytes(bytes) }
        val server = OrangeServer(ServerConfig(port = 0), scope, lan = LoopbackProbe())
        server.shares.add(JavaFileSource(file))
        server.start()
        return server
    }

    @Test fun connectsWithCodeListsAndDownloads() = runBlocking<Unit> {
        val bytes = ByteArray(300_000) { (it % 233).toByte() }
        val server = startHost(bytes)
        val status = server.status.value
        val tracker = TransferTracker()
        val client = RemoteClient(tracker)

        val connected = client.connect(status.url!!, status.pin!!)
        assertEquals(ConnectResult.Ok("127.0.0.1:${status.port}"), connected)

        val listed = client.listFiles()
        val ok = kotlin.test.assertIs<ListResult.Ok>(listed)
        assertTrue(ok.canDownload)
        assertEquals("src.bin", ok.files.single().name)

        val out = File(dir, "out")
        val first = kotlin.test.assertIs<DownloadResult.Saved>(client.download(ok.files.single(), out))
        assertContentEquals(bytes, first.received.file.readBytes())
        val second = kotlin.test.assertIs<DownloadResult.Saved>(client.download(ok.files.single(), out))
        assertEquals("src (1).bin", second.received.file.name)
        assertTrue(out.listFiles().orEmpty().none { it.name.endsWith(".part") })

        val record = tracker.history.value.first()
        assertEquals(TransferStatus.DONE, record.status)
        assertEquals(TransferDirection.UPLOAD, record.direction)
        assertEquals(bytes.size.toLong(), record.doneBytes)
        server.stop()
    }

    @Test fun connectsWithJoinLinkWithoutCode() = runBlocking<Unit> {
        val server = startHost(ByteArray(10))
        val client = RemoteClient(TransferTracker())
        assertTrue(client.connect(server.status.value.joinUrl!!, "") is ConnectResult.Ok)
        server.stop()
    }

    @Test fun wrongCodeIsReportedAndEventuallyLocked() = runBlocking<Unit> {
        val server = startHost(ByteArray(10))
        val url = server.status.value.url!!
        val client = RemoteClient(TransferTracker())
        assertEquals(ConnectResult.NeedsCode, client.connect(url, ""))
        val wrong = if (server.status.value.pin == "000000") "111111" else "000000"
        repeat(5) { assertEquals(ConnectResult.WrongPin, client.connect(url, wrong)) }
        assertTrue(client.connect(url, server.status.value.pin!!) is ConnectResult.Locked)
        server.stop()
    }

    @Test fun unreachableAndPublicAddresses() = runBlocking<Unit> {
        val client = RemoteClient(TransferTracker())
        assertEquals(ConnectResult.Unreachable, client.connect("127.0.0.1:1", "123456"))
        assertEquals(ConnectResult.InvalidAddress, client.connect("8.8.8.8:80", "123456"))
    }

    @Test fun connectsByApprovalWhenTheHostTapsAllow() = runBlocking<Unit> {
        val server = startHost(ByteArray(10))
        val client = RemoteClient(TransferTracker())
        var seenLabel: String? = null
        coroutineScope {
            val approver = launch(Dispatchers.Default) {
                waitFor { server.accessRequests.value.isNotEmpty() }
                val request = server.accessRequests.value.first()
                seenLabel = request.label
                server.answerAccess(request.id, true)
            }
            val result = client.connectByRequest(server.status.value.url!!, "Telefon Jana")
            approver.join()
            assertTrue(result is ConnectResult.Ok, result.toString())
        }
        assertEquals("Telefon Jana", seenLabel)
        assertTrue(client.listFiles() is ListResult.Ok)
        server.stop()
    }

    @Test fun deniedAndCancelledRequests() = runBlocking<Unit> {
        val server = startHost(ByteArray(10))
        val url = server.status.value.url!!
        coroutineScope {
            val denier = launch(Dispatchers.Default) {
                waitFor { server.accessRequests.value.isNotEmpty() }
                server.answerAccess(server.accessRequests.value.first().id, false)
            }
            assertEquals(ConnectResult.Denied, RemoteClient(TransferTracker()).connectByRequest(url, "X"))
            denier.join()
        }
        val client = RemoteClient(TransferTracker())
        coroutineScope {
            val canceller = launch(Dispatchers.Default) {
                delay(400)
                client.cancelConnect()
            }
            assertEquals(ConnectResult.Cancelled, client.connectByRequest(url, "Y"))
            canceller.join()
        }
        server.stop()
    }

    @Test fun listingWithoutSessionReportsExpired() = runBlocking<Unit> {
        val client = RemoteClient(TransferTracker())
        assertEquals(ListResult.SessionExpired, client.listFiles())
        assertEquals(DownloadResult.Failed("not_connected"), client.download(RemoteFile("x", "x", 1), dir))
    }
}

class RemoteCoordinatorTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir = newTempDir("od-remote-coord")

    @AfterTest fun cleanup() {
        scope.cancel()
        dir.deleteRecursively()
    }

    private fun coordinator(name: String, onReceived: suspend (ReceivedFile) -> Unit = {}) = HostCoordinator(
        scope = scope,
        initialSettings = HostSettings(port = 0, idleMinutes = 15, saveDir = File(dir, name)),
        lan = LoopbackProbe(),
        onFileReceived = onReceived,
    )

    @Test fun oneDeviceSendsAnotherConnectsWithCodeAndDownloads() = runBlocking<Unit> {
        val bytes = ByteArray(50_000) { (it % 97).toByte() }
        val src = File(dir, "photo.jpg").apply { writeBytes(bytes) }
        val sender = coordinator("sender-incoming")
        assertTrue(sender.start(HostMode.SEND, listOf(JavaFileSource(src))))
        val shown = sender.snapshot.value.status

        val received = mutableListOf<ReceivedFile>()
        val receiver = coordinator("receiver-incoming") { received += it }
        assertTrue(receiver.connectRemote(shown.url!!, shown.pin!!))
        waitFor { receiver.snapshot.value.remote?.files?.size == 1 }
        assertEquals(false, receiver.snapshot.value.remote?.connecting)

        // while connected, this device cannot also host
        assertEquals(false, receiver.start(HostMode.RECEIVE))

        receiver.downloadRemote(receiver.snapshot.value.remote!!.files.map { it.id })
        waitFor { received.isNotEmpty() }
        assertContentEquals(bytes, received.single().file.readBytes())
        assertTrue(receiver.snapshot.value.history.any { it.status == TransferStatus.DONE })

        receiver.disconnectRemote()
        assertEquals(null, receiver.snapshot.value.remote)
        sender.stop()
        sender.close()
        receiver.close()
    }

    @Test fun receiverConnectsWithoutACodeAfterTheSenderAllows() = runBlocking<Unit> {
        val src = File(dir, "doc.txt").apply { writeText("hello") }
        val sender = coordinator("sa")
        assertTrue(sender.start(HostMode.SEND, listOf(JavaFileSource(src))))
        val url = sender.snapshot.value.status.url!!
        val receiver = coordinator("ra")

        coroutineScope {
            val approver = launch(Dispatchers.Default) {
                waitFor { sender.snapshot.value.requests.isNotEmpty() }
                sender.answerAccess(sender.snapshot.value.requests.first().id, true)
            }
            assertTrue(receiver.connectRemoteByApproval(url))
            approver.join()
        }
        waitFor { receiver.snapshot.value.remote?.files?.size == 1 }
        waitFor { sender.snapshot.value.requests.isEmpty() }
        receiver.disconnectRemote()
        sender.stop()
        sender.close()
        receiver.close()
    }

    @Test fun wrongCodeLeavesANoticeAndNoConnection() = runBlocking<Unit> {
        val sender = coordinator("s")
        assertTrue(sender.start(HostMode.SEND))
        val shown = sender.snapshot.value.status
        val receiver = coordinator("r")
        assertEquals(false, receiver.connectRemote(shown.url!!, "111111".takeIf { it != shown.pin } ?: "222222"))
        assertEquals(null, receiver.snapshot.value.remote)
        assertTrue(receiver.snapshot.value.notice.orEmpty().contains("kod", ignoreCase = true))
        sender.stop()
        sender.close()
        receiver.close()
    }

    @Test fun lostSenderEndsTheConnection() = runBlocking<Unit> {
        val sender = coordinator("s2")
        assertTrue(sender.start(HostMode.SEND))
        val shown = sender.snapshot.value.status
        val receiver = coordinator("r2")
        assertTrue(receiver.connectRemote(shown.url!!, shown.pin!!))
        sender.stop()
        waitFor(timeoutMs = 15_000) { receiver.snapshot.value.remote == null }
        assertTrue(receiver.snapshot.value.notice.orEmpty().isNotEmpty())
        sender.close()
        receiver.close()
    }
}
