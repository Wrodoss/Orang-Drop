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
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** Endpoint tests run in-process through Ktor's test host: no sockets, no real network. */
class RoutesTest {
    private val clock = FakeClock()
    private val saveDir = newTempDir("od-save")
    private val shareDir = newTempDir("od-share")

    @AfterTest fun cleanup() {
        saveDir.deleteRecursively()
        shareDir.deleteRecursively()
    }

    private fun config(download: Boolean = true, upload: Boolean = true, max: Long = 10_000) = ServerConfig(
        port = 0,
        allowDownload = download,
        allowUpload = upload,
        saveDir = if (upload) saveDir else null,
        maxUploadBytes = max,
    )

    private fun runApp(
        cfg: ServerConfig = config(),
        filter: (String) -> Boolean = { true },
        block: suspend ApplicationTestBuilder.(ServerCore) -> Unit,
    ) = testApplication {
        val core = ServerCore(cfg, clock, filter)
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

    private fun shareFile(core: ServerCore, name: String, bytes: ByteArray): SharedFile {
        val file = File(shareDir, name).apply { writeBytes(bytes) }
        return core.shares.add(JavaFileSource(file))
    }

    private suspend fun waitUntil(timeoutMs: Long = 3_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > end) fail("condition not met within ${timeoutMs}ms")
            withContext(Dispatchers.Default) { delay(20) }
        }
    }

    private suspend fun HttpResponse.obj(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun HttpClient.upload(name: String, body: ByteArray, csrf: Boolean = true): HttpResponse =
        post("/api/upload?name=$name") {
            if (csrf) header("X-OrangeDrop", "1")
            setBody(body)
        }

    private suspend fun HttpClient.sendPin(pin: String, csrf: Boolean = true): HttpResponse =
        post("/api/pin") {
            if (csrf) header("X-OrangeDrop", "1")
            contentType(ContentType.Application.Json)
            setBody("""{"pin":"$pin"}""")
        }

    // ---- static page ---------------------------------------------------------------------------------

    @Test fun servesPageAndAssetsWithSecurityHeaders() = runApp { _ ->
        val client = newClient()
        val page = client.get("/")
        assertEquals(HttpStatusCode.OK, page.status)
        assertTrue(page.bodyAsText().contains("OrangeDrop"))
        assertEquals("nosniff", page.headers["X-Content-Type-Options"])
        assertTrue(page.headers["Content-Security-Policy"].orEmpty().contains("default-src 'none'"))
        assertEquals("DENY", page.headers["X-Frame-Options"])

        val js = client.get("/assets/app.js")
        assertEquals(HttpStatusCode.OK, js.status)
        assertTrue(js.headers[HttpHeaders.ContentType].orEmpty().startsWith("text/javascript"))
        assertEquals(HttpStatusCode.OK, client.get("/assets/app.css").status)
    }

    @Test fun unknownAssetsAndTraversalAre404() = runApp { _ ->
        val client = newClient()
        assertEquals(HttpStatusCode.NotFound, client.get("/assets/secret.txt").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/assets/..%2Fapp.js").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/assets/%2e%2e%2f%2e%2e%2fetc%2fpasswd").status)
    }

    @Test fun nonLanClientsAreRefused() = runApp(filter = { false }) { core ->
        val client = newClient()
        assertEquals(HttpStatusCode.Forbidden, client.get("/").status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/j/${core.auth.joinToken}").status)
        assertEquals(HttpStatusCode.Forbidden, client.sendPin(core.auth.pin.value).status)
    }

    // ---- authentication ------------------------------------------------------------------------------

    @Test fun apiRequiresASession() = runApp { core ->
        val client = newClient()
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/state").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/files/abc").status)
        assertEquals(HttpStatusCode.Unauthorized, client.upload("a.txt", ByteArray(3)).status)
        val forged = client.get("/api/state") { header(HttpHeaders.Cookie, "od_session=forged-token") }
        assertEquals(HttpStatusCode.Unauthorized, forged.status)
        assertTrue(core.tracker.history.value.isEmpty())
    }

    @Test fun joinLinkStartsSessionWithHardenedCookie() = runApp { core ->
        val client = newClient()
        val response = client.get("/j/${core.auth.joinToken}")
        assertEquals(HttpStatusCode.Found, response.status)
        assertEquals("/", response.headers[HttpHeaders.Location])
        val cookie = response.headers[HttpHeaders.SetCookie].orEmpty()
        assertTrue(cookie.contains("od_session="), cookie)
        assertTrue(cookie.contains("HttpOnly"), cookie)
        assertTrue(cookie.contains("SameSite=Strict"), cookie)
        assertEquals(HttpStatusCode.OK, client.get("/api/state").status)
    }

    @Test fun wrongJoinTokenRedirectsWithoutCookie() = runApp { _ ->
        val client = newClient()
        val response = client.get("/j/not-the-token")
        assertEquals(HttpStatusCode.Found, response.status)
        assertEquals("/#invalid", response.headers[HttpHeaders.Location])
        assertNull(response.headers[HttpHeaders.SetCookie])
    }

    @Test fun pinLoginWorksAndWrongPinIsRejected() = runApp { core ->
        val client = newClient()
        assertEquals(HttpStatusCode.Unauthorized, client.sendPin("abc").status)
        assertEquals(HttpStatusCode.Forbidden, client.sendPin(core.auth.pin.value, csrf = false).status)
        assertEquals(HttpStatusCode.OK, client.sendPin(core.auth.pin.value).status)
        assertEquals(HttpStatusCode.OK, client.get("/api/state").status)
    }

    @Test fun repeatedWrongPinsLockTheClientOut() = runApp { core ->
        val client = newClient()
        repeat(5) { assertEquals(HttpStatusCode.Unauthorized, client.sendPin("000000x").status) }
        val locked = client.sendPin(core.auth.pin.value)
        assertEquals(HttpStatusCode.TooManyRequests, locked.status)
        assertTrue((locked.headers[HttpHeaders.RetryAfter]?.toLongOrNull() ?: 0L) > 0L)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/state").status)
    }

    @Test fun malformedPinBodiesAreRejected() = runApp { _ ->
        val client = newClient()
        val garbage = client.post("/api/pin") {
            header("X-OrangeDrop", "1")
            setBody("not json")
        }
        assertEquals(HttpStatusCode.BadRequest, garbage.status)
        val huge = client.post("/api/pin") {
            header("X-OrangeDrop", "1")
            setBody("x".repeat(5_000))
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, huge.status)
    }

    @Test fun logoutEndsTheSession() = runApp { core ->
        val client = signedIn(core)
        assertEquals(HttpStatusCode.OK, client.get("/api/state").status)
        val noCsrf = client.post("/api/logout")
        assertEquals(HttpStatusCode.Forbidden, noCsrf.status)
        val out = client.post("/api/logout") { header("X-OrangeDrop", "1") }
        assertEquals(HttpStatusCode.OK, out.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/state").status)
    }

    @Test fun joiningEmitsADeviceEvent() = runApp { core ->
        coroutineScope {
            val pending = async(start = CoroutineStart.UNDISPATCHED) { core.events.first() }
            val client = newClient()
            client.get("/j/${core.auth.joinToken}") {
                header(HttpHeaders.UserAgent, "Mozilla/5.0 (Windows NT 10.0) Chrome/126.0 Safari/537.36")
            }
            val event = withTimeout(3_000) { pending.await() }
            val joined = assertIs<ServerEvent.DeviceJoined>(event)
            assertEquals("Chrome (Windows)", joined.label)
            assertTrue(joined.viaQr)
        }
    }

    // ---- state & downloads ---------------------------------------------------------------------------

    @Test fun stateListsFilesAndCapabilities() = runApp { core ->
        val file = shareFile(core, "notes.txt", "hello".toByteArray())
        val client = signedIn(core)
        val state = client.get("/api/state").obj()
        assertTrue(state["canDownload"]!!.jsonPrimitive.boolean)
        assertTrue(state["canUpload"]!!.jsonPrimitive.boolean)
        assertEquals(10_000L, state["maxUploadBytes"]!!.jsonPrimitive.long)
        val entry = state["files"]!!.jsonArray.single().jsonObject
        assertEquals(file.id, entry["id"]!!.jsonPrimitive.content)
        assertEquals("notes.txt", entry["name"]!!.jsonPrimitive.content)
        assertEquals(5L, entry["size"]!!.jsonPrimitive.long)
    }

    @Test fun downloadStreamsTheWholeFileAndRecordsHistory() = runApp { core ->
        val bytes = ByteArray(5_000) { (it % 251).toByte() }
        val file = shareFile(core, "data.bin", bytes)
        val client = signedIn(core)
        val response = client.get("/api/files/${file.id}")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("bytes", response.headers[HttpHeaders.AcceptRanges])
        assertTrue(response.headers[HttpHeaders.ContentDisposition].orEmpty().contains("filename=\"data.bin\""))
        assertContentEquals(bytes, response.bodyAsBytes())

        waitUntil { core.tracker.history.value.isNotEmpty() }
        val record = core.tracker.history.value.first()
        assertEquals(TransferStatus.DONE, record.status)
        assertEquals(TransferDirection.DOWNLOAD, record.direction)
        assertEquals(5_000L, record.doneBytes)
        assertTrue(core.tracker.active.value.isEmpty())
    }

    @Test fun rangeRequestsReturnPartialContent() = runApp { core ->
        val bytes = ByteArray(5_000) { (it % 251).toByte() }
        val file = shareFile(core, "data.bin", bytes)
        val client = signedIn(core)

        val middle = client.get("/api/files/${file.id}") { header(HttpHeaders.Range, "bytes=1000-1999") }
        assertEquals(HttpStatusCode.PartialContent, middle.status)
        assertEquals("bytes 1000-1999/5000", middle.headers[HttpHeaders.ContentRange])
        assertContentEquals(bytes.copyOfRange(1000, 2000), middle.bodyAsBytes())

        val tail = client.get("/api/files/${file.id}") { header(HttpHeaders.Range, "bytes=-100") }
        assertEquals(HttpStatusCode.PartialContent, tail.status)
        assertContentEquals(bytes.copyOfRange(4900, 5000), tail.bodyAsBytes())

        val beyond = client.get("/api/files/${file.id}") { header(HttpHeaders.Range, "bytes=9000-") }
        assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, beyond.status)
        assertEquals("bytes */5000", beyond.headers[HttpHeaders.ContentRange])
    }

    @Test fun emptyFilesDownloadAsEmptyBody() = runApp { core ->
        val file = shareFile(core, "empty.txt", ByteArray(0))
        val client = signedIn(core)
        val response = client.get("/api/files/${file.id}")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(0, response.bodyAsBytes().size)
        assertTrue(core.tracker.active.value.isEmpty())
    }

    @Test fun unknownFileIdsAre404AndPathsAreNotAccepted() = runApp { core ->
        shareFile(core, "a.txt", "x".toByteArray())
        val client = signedIn(core)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/files/doesnotexist").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/files/..%2F..%2Fetc%2Fpasswd").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/files/${File(shareDir, "a.txt").absolutePath}").status)
    }

    @Test fun downloadsCanBeDisabled() = runApp(config(download = false, upload = true)) { core ->
        val file = shareFile(core, "a.txt", "x".toByteArray())
        val client = signedIn(core)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/files/${file.id}").status)
        val state = client.get("/api/state").obj()
        assertEquals(false, state["canDownload"]!!.jsonPrimitive.boolean)
        assertTrue(state["files"]!!.jsonArray.isEmpty())
    }

    // ---- uploads -------------------------------------------------------------------------------------

    private fun partFiles(): List<File> = saveDir.walkTopDown().filter { it.name.endsWith(".part") }.toList()

    @Test fun uploadSavesFileAndRecordsHistory() = runApp { core ->
        val client = signedIn(core)
        val response = client.upload("hello.txt", "hello".toByteArray())
        assertEquals(HttpStatusCode.Created, response.status)
        val body = response.obj()
        assertEquals("hello.txt", body["name"]!!.jsonPrimitive.content)
        assertEquals(5L, body["size"]!!.jsonPrimitive.long)
        assertEquals("hello", File(saveDir, "hello.txt").readText())
        val record = core.tracker.history.value.first()
        assertEquals(TransferDirection.UPLOAD, record.direction)
        assertEquals(TransferStatus.DONE, record.status)
        assertTrue(partFiles().isEmpty())
    }

    @Test fun uploadNeverOverwrites() = runApp { core ->
        val client = signedIn(core)
        client.upload("hello.txt", "one".toByteArray())
        val second = client.upload("hello.txt", "two".toByteArray()).obj()
        assertEquals("hello (1).txt", second["name"]!!.jsonPrimitive.content)
        assertEquals("one", File(saveDir, "hello.txt").readText())
        assertEquals("two", File(saveDir, "hello (1).txt").readText())
    }

    @Test fun uploadKeepsFolderStructure() = runApp { core ->
        val client = signedIn(core)
        val response = client.upload("Trip%2FDay%201%2Fa.txt", "x".toByteArray())
        assertEquals(HttpStatusCode.Created, response.status)
        assertEquals("x", File(saveDir, "Trip/Day 1/a.txt").readText())
    }

    @Test fun uploadRejectsTraversal() = runApp { core ->
        val client = signedIn(core)
        for (name in listOf("..%2F..%2Fevil.txt", "a%2F..%2F..%2Fevil.txt", "..%5Cevil.txt")) {
            val response = client.upload(name, "x".toByteArray())
            assertEquals(HttpStatusCode.BadRequest, response.status, name)
            assertEquals("invalid_name", response.obj()["error"]!!.jsonPrimitive.content)
        }
        val outside = File(saveDir.canonicalFile.parentFile, "evil.txt")
        assertTrue(!outside.exists())
        assertTrue(saveDir.listFiles().orEmpty().isEmpty())
    }

    @Test fun uploadEnforcesSizeLimit() = runApp { core ->
        val client = signedIn(core)
        val response = client.upload("big.bin", ByteArray(20_000))
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
        assertEquals("too_large", response.obj()["error"]!!.jsonPrimitive.content)
        assertTrue(partFiles().isEmpty())
        assertTrue(saveDir.listFiles().orEmpty().none { it.name == "big.bin" })
        assertTrue(core.tracker.active.value.isEmpty())
    }

    @Test fun uploadNeedsCsrfHeaderAndName() = runApp { core ->
        val client = signedIn(core)
        assertEquals(HttpStatusCode.Forbidden, client.upload("a.txt", ByteArray(3), csrf = false).status)
        val noName = client.post("/api/upload") { header("X-OrangeDrop", "1"); setBody(ByteArray(3)) }
        assertEquals(HttpStatusCode.BadRequest, noName.status)
        assertTrue(saveDir.listFiles().orEmpty().isEmpty())
    }

    @Test fun uploadCanBeDisabled() = runApp(config(download = true, upload = false)) { core ->
        val client = signedIn(core)
        val response = client.upload("a.txt", ByteArray(3))
        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertEquals("upload_disabled", response.obj()["error"]!!.jsonPrimitive.content)
    }

    @Test fun uploadEmitsFileReceivedEvent() = runApp { core ->
        val client = signedIn(core)
        coroutineScope {
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                core.events.first { it is ServerEvent.FileReceived }
            }
            client.upload("report.pdf", ByteArray(42))
            val event = assertIs<ServerEvent.FileReceived>(withTimeout(3_000) { pending.await() })
            assertEquals("report.pdf", event.name)
            assertEquals(42L, event.sizeBytes)
        }
    }
}
