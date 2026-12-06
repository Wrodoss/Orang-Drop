package app.orangedrop.core

import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class FolderAndPathTest {
    private val dir = newTempDir("od-folders")

    @AfterTest fun cleanup() { dir.deleteRecursively() }

    private fun write(path: String, text: String = "x"): File =
        File(dir, path).apply { parentFile.mkdirs(); writeText(text) }

    @Test fun scannerKeepsStructureUnderTheFolderName() {
        write("Photos/a.jpg")
        write("Photos/2024/b.jpg")
        write("Photos/2024/deep/c.jpg")
        val paths = FolderScanner.scan(File(dir, "Photos")).map { it.relativePath }.sorted()
        assertEquals(listOf("Photos/2024/b.jpg", "Photos/2024/deep/c.jpg", "Photos/a.jpg"), paths)
    }

    @Test fun scanAllMixesFilesAndSeveralFolders() {
        write("A/1.txt"); write("B/2.txt"); val loose = write("loose.txt")
        val sources = FolderScanner.scanAll(listOf(File(dir, "A"), File(dir, "B"), loose))
        assertEquals(listOf("A/1.txt", "B/2.txt", null), sources.map { it.relativePath })
        assertEquals("loose.txt", sources.last().name)
    }

    @Test fun scannerSkipsNonExistentPaths() {
        assertTrue(FolderScanner.scan(File(dir, "nope")).isEmpty())
    }

    @Test fun sharedPathsAreSanitizedAndSafe() {
        assertEquals("a.txt", SharePaths.normalize(null, "a.txt"))
        assertEquals("Dir/sub/a.txt", SharePaths.normalize("Dir\\sub/a.txt", "a.txt"))
        assertEquals("etc/passwd", SharePaths.normalize("../../etc/./passwd", "passwd"))
        assertEquals("_CON.txt", SharePaths.normalize(null, "CON.txt"))
        assertEquals("file", SharePaths.normalize("///", "..."))
    }

    @Test fun groupsCollapseFoldersAndKeepLooseFiles() {
        val registry = ShareRegistry()
        registry.add(JavaFileSource(write("one.txt")))
        registry.add(JavaFileSource(write("Pics/a.jpg", "12345"), relativePath = "Pics/a.jpg"))
        registry.add(JavaFileSource(write("Pics/b.jpg", "123"), relativePath = "Pics/b.jpg"))
        registry.add(JavaFileSource(write("Docs/c.pdf"), relativePath = "Docs/sub/c.pdf"))
        val items = ShareGroups.group(registry.files.value)
        assertEquals(listOf("one.txt", "Pics", "Docs"), items.map { it.label })
        assertEquals(listOf(false, true, true), items.map { it.isFolder })
        val pics = items[1]
        assertEquals(2, pics.count)
        assertEquals(8L, pics.totalSize)
        registry.removeAll(pics.ids)
        assertEquals(listOf("one.txt", "Docs"), ShareGroups.group(registry.files.value).map { it.label })
    }

    @Test fun bytesSourceServesTextFromAnOffset() {
        val source = BytesSource("Tekst.txt", "Zażółć gęślą".toByteArray())
        val all = "Zażółć gęślą".toByteArray()
        assertEquals(all.size.toLong(), source.size)
        assertContentEquals(all, source.open(0).readBytes())
        assertContentEquals(all.copyOfRange(all.size - 5, all.size), source.open(source.size - 5).readBytes())
        assertEquals("text/plain", MimeTypes.guess(source.name, source.mimeType))
    }
}

class ZipWriterTest {
    private val dir = newTempDir("od-zip")

    @AfterTest fun cleanup() { dir.deleteRecursively() }

    private fun shared(path: String, bytes: ByteArray): SharedFile {
        val file = File(dir, "src-${path.hashCode()}-${bytes.size}").apply { writeBytes(bytes) }
        return ShareRegistry().add(JavaFileSource(file, name = path.substringAfterLast('/'), relativePath = path))
    }

    private fun entries(zip: ByteArray): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zip)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                out[entry.name] = zis.readBytes()
            }
        }
        return out
    }

    @Test fun zipContainsEveryFileWithItsFolder() {
        val a = ByteArray(1000) { it.toByte() }
        val b = ByteArray(5) { 7 }
        val sink = TestSink()
        val out = ByteArrayOutputStream()
        ZipWriter.write(out, listOf(shared("Pics/a.bin", a), shared("b.bin", b)), sink)
        val contents = entries(out.toByteArray())
        assertEquals(listOf("Pics/a.bin", "b.bin"), contents.keys.toList())
        assertContentEquals(a, contents.getValue("Pics/a.bin"))
        assertContentEquals(b, contents.getValue("b.bin"))
        assertEquals(1005L, sink.bytes)
    }

    @Test fun duplicateNamesGetACounter() {
        val out = ByteArrayOutputStream()
        ZipWriter.write(out, listOf(shared("x/a.txt", ByteArray(1)), shared("x/a.txt", ByteArray(2))), TestSink())
        assertEquals(listOf("x/a.txt", "x/a (1).txt"), entries(out.toByteArray()).keys.toList())
    }

    @Test fun cancellationStopsTheZip() {
        kotlin.test.assertFailsWith<java.io.IOException> {
            ZipWriter.write(ByteArrayOutputStream(), listOf(shared("a.txt", ByteArray(10))), TestSink(cancelled = true))
        }
    }
}

class StorageTest {
    private val dir = newTempDir("od-store")

    @AfterTest fun cleanup() { dir.deleteRecursively() }

    @Test fun fileStoreRoundTripsAndSurvivesANewInstance() {
        val store = FileKeyValueStore(File(dir, "state"))
        assertNull(store.get("history"))
        store.put("history", "[1,2,3]")
        assertEquals("[1,2,3]", FileKeyValueStore(File(dir, "state")).get("history"))
        store.put("history", "[]")
        assertEquals("[]", store.get("history"))
        store.remove("history")
        assertNull(store.get("history"))
    }

    @Test fun fileStoreRejectsOddKeys() {
        val store = FileKeyValueStore(dir)
        kotlin.test.assertFailsWith<IllegalArgumentException> { store.put("../evil", "x") }
    }

    @Test fun deviceIdentityIsStable() {
        val store = MemoryStore()
        val first = DeviceIdentity(store).id
        assertEquals(first, DeviceIdentity(store).id)
        assertTrue(first.length in 8..40)
    }

    @Test fun trustedDevicesKeepOnlyAHashAndCanBeForgotten() {
        val store = MemoryStore()
        val trusted = TrustedDevices(store)
        val token = trusted.add("Pixel 8")
        assertNull(trusted.match("wrong"))
        val device = assertNotNull(trusted.match(token))
        assertEquals("Pixel 8", device.name)
        assertTrue(!store.get("trusted_devices").orEmpty().contains(token)) // only a hash is stored
        // survives a restart
        assertNotNull(TrustedDevices(store).match(token))
        trusted.forget(device.id)
        assertNull(trusted.match(token))
        assertTrue(TrustedDevices(store).devices.value.isEmpty())
    }

    @Test fun knownHostsStoreTokensPerHost() {
        val hosts = KnownHosts(MemoryStore())
        assertNull(hosts.get("host-a"))
        hosts.put("host-a", "t1")
        hosts.put("host-b", "t2")
        assertEquals("t1", hosts.get("host-a"))
        hosts.clear()
        assertNull(hosts.get("host-b"))
    }
}

class RememberedDeviceTest {
    private val clock = FakeClock()
    private val trust = TrustedDevices(MemoryStore(), clock)
    private val auth = AuthManager(AuthConfig(), clock, trust)

    @Test fun rememberingHandsOutATokenOnce() {
        val id = assertIs<RequestResult.Created>(auth.requestAccess("10.0.0.2", "UA", "Pixel")).id
        assertTrue(auth.decide(id, approve = true, remember = true))
        val approved = assertIs<RequestPoll.Approved>(auth.pollRequest(id, "10.0.0.2"))
        val token = assertNotNull(approved.trustToken)
        assertEquals("Pixel", trust.match(token)?.name)
        assertEquals(1, trust.devices.value.size)
    }

    @Test fun plainAllowDoesNotRemember() {
        val id = assertIs<RequestResult.Created>(auth.requestAccess("10.0.0.2", "UA", "Pixel")).id
        auth.decide(id, approve = true)
        assertNull(assertIs<RequestPoll.Approved>(auth.pollRequest(id, "10.0.0.2")).trustToken)
        assertTrue(trust.devices.value.isEmpty())
    }

    @Test fun aRememberedDeviceIsLetInWithoutAPrompt() {
        val first = assertIs<RequestResult.Created>(auth.requestAccess("10.0.0.2", "UA", "Pixel")).id
        auth.decide(first, approve = true, remember = true)
        val token = assertNotNull(assertIs<RequestPoll.Approved>(auth.pollRequest(first, "10.0.0.2")).trustToken)

        val second = assertIs<RequestResult.Created>(auth.requestAccess("10.0.0.2", "UA", "Whatever", token)).id
        assertTrue(auth.pendingRequests.value.isEmpty())
        val approved = assertIs<RequestPoll.Approved>(auth.pollRequest(second, "10.0.0.2"))
        assertNotNull(auth.authenticate(approved.granted.sessionToken))
    }

    @Test fun aWrongOrForgottenTokenStillNeedsAnAnswer() {
        val first = assertIs<RequestResult.Created>(auth.requestAccess("10.0.0.2", "UA", "Pixel")).id
        auth.decide(first, approve = true, remember = true)
        val token = assertNotNull(assertIs<RequestPoll.Approved>(auth.pollRequest(first, "10.0.0.2")).trustToken)

        assertIs<RequestResult.Created>(auth.requestAccess("10.0.0.3", "UA", "Intruder", "forged-token"))
        assertEquals(1, auth.pendingRequests.value.size)

        trust.forget(trust.devices.value.single().id)
        assertIs<RequestResult.Created>(auth.requestAccess("10.0.0.2", "UA", "Pixel", token))
        assertEquals(2, auth.pendingRequests.value.size)
    }
}

class FeatureRoutesTest {
    private val clock = FakeClock()
    private val dir = newTempDir("od-routes2")

    @AfterTest fun cleanup() { dir.deleteRecursively() }

    private fun runApp(block: suspend ApplicationTestBuilder.(ServerCore) -> Unit) = testApplication {
        val core = ServerCore(ServerConfig(port = 0), clock, clientFilter = { true }, hostId = "host-id-abcdefgh")
        application { orangeModule(core) }
        block(core)
    }

    private fun ApplicationTestBuilder.newClient(): HttpClient = createClient {
        install(HttpCookies)
        followRedirects = false
    }

    private suspend fun ApplicationTestBuilder.signedIn(core: ServerCore): HttpClient {
        val client = newClient()
        assertEquals(HttpStatusCode.Found, client.get("/j/${core.auth.joinToken}").status)
        return client
    }

    private fun share(core: ServerCore, relative: String?, name: String, bytes: ByteArray): SharedFile {
        val file = File(dir, "f-${core.shares.files.value.size}-$name").apply { writeBytes(bytes) }
        return core.shares.add(JavaFileSource(file, name = name, relativePath = relative))
    }

    @Test fun helloIsPublicAndNamesTheHost() = runApp { _ ->
        val reply = newClient().get("/api/hello")
        assertEquals(HttpStatusCode.OK, reply.status)
        val json = Json.parseToJsonElement(reply.bodyAsText()).jsonObject
        assertEquals("OrangeDrop", json["app"]?.jsonPrimitive?.content)
        assertEquals("host-id-abcdefgh", json["hostId"]?.jsonPrimitive?.content)
    }

    @Test fun stateListsRelativePaths() = runApp { core ->
        share(core, "Pics/2024/a.jpg", "a.jpg", ByteArray(3))
        val client = signedIn(core)
        val files = Json.parseToJsonElement(client.get("/api/state").bodyAsText()).jsonObject["files"].toString()
        assertTrue(files.contains("\"path\":\"Pics/2024/a.jpg\""), files)
        assertTrue(files.contains("\"name\":\"a.jpg\""), files)
    }

    @Test fun zipDownloadContainsEverythingWithFolders() = runApp { core ->
        val a = ByteArray(2_000) { (it % 251).toByte() }
        share(core, "Pics/a.bin", "a.bin", a)
        share(core, null, "b.txt", "hello".toByteArray())
        val client = signedIn(core)
        val response = client.get("/api/zip")
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.headers[HttpHeaders.ContentDisposition].orEmpty().contains("OrangeDrop.zip"))
        val names = HashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(response.bodyAsBytes())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                names[entry.name] = zis.readBytes()
            }
        }
        assertContentEquals(a, names.getValue("Pics/a.bin"))
        assertEquals("hello", String(names.getValue("b.txt")))
    }

    @Test fun zipNeedsASessionAndSomethingToZip() = runApp { core ->
        assertEquals(HttpStatusCode.Unauthorized, newClient().get("/api/zip").status)
        assertEquals(HttpStatusCode.NotFound, signedIn(core).get("/api/zip").status)
    }
}

class ResumeAndFolderDownloadTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir = newTempDir("od-resume")

    @AfterTest fun cleanup() {
        scope.cancel()
        dir.deleteRecursively()
    }

    private suspend fun startHost(vararg sources: FileSource): OrangeServer {
        val server = OrangeServer(ServerConfig(port = 0), scope, lan = LoopbackProbe())
        sources.forEach { server.shares.add(it) }
        server.start()
        return server
    }

    private suspend fun connect(server: OrangeServer, tracker: TransferTracker = TransferTracker()): RemoteClient {
        val client = RemoteClient(tracker)
        val status = server.status.value
        assertTrue(client.connect(status.url!!, status.pin!!) is ConnectResult.Ok)
        return client
    }

    @Test fun foldersAreRecreatedOnTheReceiver() = runBlocking<Unit> {
        File(dir, "Trip/day1").mkdirs()
        val one = File(dir, "Trip/day1/a.txt").apply { writeText("A") }
        val two = File(dir, "Trip/b.txt").apply { writeText("BB") }
        val server = startHost(
            JavaFileSource(one, relativePath = "Trip/day1/a.txt"),
            JavaFileSource(two, relativePath = "Trip/b.txt"),
        )
        val client = connect(server)
        val listed = assertIs<ListResult.Ok>(client.listFiles())
        assertEquals(setOf("Trip/day1/a.txt", "Trip/b.txt"), listed.files.map { it.path }.toSet())

        val out = File(dir, "out")
        val saved = listed.files.map { assertIs<DownloadResult.Saved>(client.download(it, out)) }
        assertEquals("A", File(out, "Trip/day1/a.txt").readText())
        assertEquals("BB", File(out, "Trip/b.txt").readText())
        assertEquals(setOf("Trip/day1/a.txt", "Trip/b.txt"), saved.map { it.received.relativePath }.toSet())
        server.stop()
    }

    @Test fun aMaliciousPathCannotEscapeTheSaveFolder() = runBlocking<Unit> {
        val server = startHost(BytesSource("x.txt", "x".toByteArray()))
        val client = connect(server)
        val out = File(dir, "out")
        val result = client.download(RemoteFile("whatever", "evil.txt", "../../evil.txt", 1), out)
        assertEquals(DownloadResult.Failed("invalid_name"), result)
        assertTrue(!File(dir, "evil.txt").exists())
        server.stop()
    }

    @Test fun aPartialFileIsResumedWithARangeRequest() = runBlocking<Unit> {
        val bytes = ByteArray(400_000) { (it % 241).toByte() }
        val src = File(dir, "big.bin").apply { writeBytes(bytes) }
        val server = startHost(JavaFileSource(src))
        val tracker = TransferTracker()
        val client = connect(server, tracker)
        val file = assertIs<ListResult.Ok>(client.listFiles()).files.single()

        val out = File(dir, "out").apply { mkdirs() }
        val partial = File(out, ".orangedrop-test.part").apply { writeBytes(bytes.copyOf(150_000)) }
        val saved = assertIs<DownloadResult.Saved>(client.downloadResuming(file, out, partial))
        assertContentEquals(bytes, saved.received.file.readBytes())
        assertEquals(bytes.size.toLong(), tracker.history.value.first().doneBytes)
        assertTrue(!partial.exists())
        server.stop()
    }

    @Test fun aCorruptOversizedPartialStartsOver() = runBlocking<Unit> {
        val bytes = ByteArray(1_000) { it.toByte() }
        val src = File(dir, "small.bin").apply { writeBytes(bytes) }
        val server = startHost(JavaFileSource(src))
        val client = connect(server)
        val file = assertIs<ListResult.Ok>(client.listFiles()).files.single()
        val out = File(dir, "out").apply { mkdirs() }
        val partial = File(out, ".orangedrop-bad.part").apply { writeBytes(ByteArray(5_000)) }
        val saved = assertIs<DownloadResult.Saved>(client.downloadResuming(file, out, partial))
        assertContentEquals(bytes, saved.received.file.readBytes())
        server.stop()
    }

    @Test fun reconnectsWithoutATapAfterTheHostRemembersTheDevice() = runBlocking<Unit> {
        val store = MemoryStore()
        val trusted = TrustedDevices(store)
        val server = OrangeServer(
            ServerConfig(port = 0), scope, lan = LoopbackProbe(), hostId = "host-test-0001", trust = trusted,
        )
        server.start()
        val url = server.status.value.url!!
        val known = KnownHosts(MemoryStore())

        coroutineScope {
            val approver = launch(Dispatchers.Default) {
                withTimeout(5_000) { while (server.accessRequests.value.isEmpty()) delay(20) }
                server.answerAccess(server.accessRequests.value.first().id, allow = true, remember = true)
            }
            assertTrue(RemoteClient(TransferTracker(), known).connectByRequest(url, "Tel") is ConnectResult.Ok)
            approver.join()
        }
        assertEquals(1, trusted.devices.value.size)
        assertNotNull(known.get("host-test-0001"))

        // Second time: nobody answers, yet the connection succeeds at once.
        val again = RemoteClient(TransferTracker(), known).connectByRequest(url, "Tel")
        assertTrue(again is ConnectResult.Ok, again.toString())
        assertTrue(server.accessRequests.value.isEmpty())

        // After the host forgets the device the prompt is back.
        trusted.forget(trusted.devices.value.single().id)
        val client = RemoteClient(TransferTracker(), known)
        coroutineScope {
            val denier = launch(Dispatchers.Default) {
                withTimeout(5_000) { while (server.accessRequests.value.isEmpty()) delay(20) }
                server.answerAccess(server.accessRequests.value.first().id, allow = false)
            }
            assertEquals(ConnectResult.Denied, client.connectByRequest(url, "Tel"))
            denier.join()
        }
        server.stop()
    }
}

class PersistentHistoryTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir = newTempDir("od-history")

    @AfterTest fun cleanup() {
        scope.cancel()
        dir.deleteRecursively()
    }

    private fun coordinator(store: KeyValueStore) = HostCoordinator(
        scope = scope,
        initialSettings = HostSettings(port = 0, idleMinutes = 15, saveDir = File(dir, "in")),
        lan = LoopbackProbe(),
        store = store,
    )

    @Test fun historySurvivesARestartAndCanBeCleared() = runBlocking<Unit> {
        val store = MemoryStore()
        val first = coordinator(store)
        val src = File(dir, "doc.txt").apply { writeText("hello") }
        assertTrue(first.start(HostMode.SEND, listOf(JavaFileSource(src))))
        val sender = first.snapshot.value.status

        val receiver = coordinator(MemoryStore())
        assertTrue(receiver.connectRemote(sender.url!!, sender.pin!!))
        withTimeout(5_000) { while (receiver.snapshot.value.remote?.files?.size != 1) delay(20) }
        receiver.downloadRemote(receiver.snapshot.value.remote!!.files.map { it.id })
        withTimeout(10_000) { while (first.snapshot.value.history.none { it.status == TransferStatus.DONE }) delay(20) }
        first.stop()
        withTimeout(5_000) { while (store.get("history").orEmpty().isEmpty()) delay(20) }

        val restarted = coordinator(store)
        withTimeout(5_000) { while (restarted.snapshot.value.history.none { it.name == "doc.txt" }) delay(20) }
        assertNotEquals(null, store.get("device_id"))

        restarted.clearHistory()
        withTimeout(5_000) { while (restarted.snapshot.value.history.isNotEmpty()) delay(20) }
        assertTrue(coordinator(store).snapshot.value.history.isEmpty())
        first.close(); receiver.close(); restarted.close()
    }
}
