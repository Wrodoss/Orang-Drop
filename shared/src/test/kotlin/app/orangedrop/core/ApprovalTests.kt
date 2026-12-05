package app.orangedrop.core

import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class AccessRequestTest {
    private val clock = FakeClock()
    private val auth = AuthManager(AuthConfig(), clock)

    private fun create(address: String = "10.0.0.2", name: String? = "Telefon"): String =
        assertIs<RequestResult.Created>(auth.requestAccess(address, "UA", name)).id

    @Test fun requestShowsUpForTheHostWithACleanLabel() {
        val id = create(name = "Pix\nel 8\u0000")
        val request = auth.pendingRequests.value.single()
        assertEquals(id, request.id)
        assertEquals("Pixel 8", request.label)
        assertEquals("10.0.0.2", request.address)
        assertEquals(RequestPoll.Pending, auth.pollRequest(id, "10.0.0.2"))
    }

    @Test fun missingNameFallsBackToTheBrowser() {
        val result = assertIs<RequestResult.Created>(
            auth.requestAccess("10.0.0.3", "Mozilla/5.0 (Windows NT 10.0) Chrome/126.0 Safari/537.36", null),
        )
        assertEquals("Chrome (Windows)", auth.pendingRequests.value.single { it.id == result.id }.label)
    }

    @Test fun approvalGivesASessionExactlyOnce() {
        val id = create()
        assertTrue(auth.decide(id, true))
        assertTrue(auth.pendingRequests.value.isEmpty())
        val approved = assertIs<RequestPoll.Approved>(auth.pollRequest(id, "10.0.0.2"))
        assertNotNull(auth.authenticate(approved.granted.sessionToken))
        assertEquals(RequestPoll.Unknown, auth.pollRequest(id, "10.0.0.2"))
        assertEquals(false, auth.decide(id, true))
    }

    @Test fun denialIsReportedOnce() {
        val id = create()
        assertTrue(auth.decide(id, false))
        assertEquals(RequestPoll.Denied, auth.pollRequest(id, "10.0.0.2"))
        assertEquals(RequestPoll.Unknown, auth.pollRequest(id, "10.0.0.2"))
    }

    @Test fun onlyTheRequestingAddressCanCollectTheAnswer() {
        val id = create(address = "10.0.0.2")
        auth.decide(id, true)
        assertEquals(RequestPoll.Unknown, auth.pollRequest(id, "10.0.0.99"))
        assertIs<RequestPoll.Approved>(auth.pollRequest(id, "10.0.0.2"))
    }

    @Test fun unansweredRequestsExpire() {
        val id = create()
        clock.advance(91_000)
        auth.expirePending()
        assertTrue(auth.pendingRequests.value.isEmpty())
        assertEquals(RequestPoll.Unknown, auth.pollRequest(id, "10.0.0.2"))
        assertEquals(false, auth.decide(id, true))
    }

    @Test fun newRequestFromTheSameDeviceReplacesTheOldOne() {
        val first = create()
        val second = create()
        assertNotEquals(first, second)
        assertEquals(listOf(second), auth.pendingRequests.value.map { it.id })
        assertEquals(RequestPoll.Unknown, auth.pollRequest(first, "10.0.0.2"))
    }

    @Test fun floodingIsRateLimitedPerAddress() {
        repeat(6) { assertIs<RequestResult.Created>(auth.requestAccess("10.0.0.2", "UA", "x")) }
        assertIs<RequestResult.Locked>(auth.requestAccess("10.0.0.2", "UA", "x"))
        assertIs<RequestResult.Created>(auth.requestAccess("10.0.0.3", "UA", "x"))
    }

    @Test fun pendingRequestsAreCapped() {
        repeat(5) { assertIs<RequestResult.Created>(auth.requestAccess("10.0.1.$it", "UA", "x")) }
        assertIs<RequestResult.Locked>(auth.requestAccess("10.0.1.99", "UA", "x"))
    }

    @Test fun resettingCredentialsDropsPendingRequests() {
        create()
        auth.resetCredentials()
        assertTrue(auth.pendingRequests.value.isEmpty())
    }
}

class AccessRequestRoutesTest {
    private val clock = FakeClock()

    private fun runApp(block: suspend ApplicationTestBuilder.(ServerCore) -> Unit) = testApplication {
        val core = ServerCore(ServerConfig(port = 0), clock, clientFilter = { true })
        application { orangeModule(core) }
        block(core)
    }

    private fun ApplicationTestBuilder.newClient(): HttpClient = createClient {
        install(HttpCookies)
        followRedirects = false
    }

    private suspend fun HttpClient.ask(name: String? = null, csrf: Boolean = true): HttpResponse =
        post("/api/request") {
            if (csrf) header("X-OrangeDrop", "1")
            setBody(if (name == null) "" else """{"name":"$name"}""")
        }

    private suspend fun HttpResponse.field(name: String): String? =
        Json.parseToJsonElement(bodyAsText()).jsonObject[name]?.jsonPrimitive?.content

    @Test fun requestNeedsTheCsrfHeader() = runApp { _ ->
        assertEquals(HttpStatusCode.Forbidden, newClient().ask(csrf = false).status)
    }

    @Test fun allowedRequestSignsTheBrowserIn() = runApp { core ->
        val client = newClient()
        val created = client.ask("Laptop")
        assertEquals(HttpStatusCode.Accepted, created.status)
        val id = assertNotNull(created.field("id"))

        assertEquals("pending", client.get("/api/request/$id").field("status"))
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/state").status)

        assertEquals("Laptop", core.auth.pendingRequests.value.single().label)
        assertTrue(core.auth.decide(id, true))

        val approved = client.get("/api/request/$id")
        assertEquals("approved", approved.field("status"))
        assertTrue(approved.headers[HttpHeaders.SetCookie].orEmpty().contains("HttpOnly"))
        assertEquals(HttpStatusCode.OK, client.get("/api/state").status)

        assertEquals(HttpStatusCode.NotFound, client.get("/api/request/$id").status)
    }

    @Test fun deniedRequestGetsNoCookie() = runApp { core ->
        val client = newClient()
        val id = assertNotNull(client.ask().field("id"))
        core.auth.decide(id, false)
        val reply = client.get("/api/request/$id")
        assertEquals("denied", reply.field("status"))
        assertNull(reply.headers[HttpHeaders.SetCookie])
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/state").status)
    }

    @Test fun unknownIdsAre404() = runApp { _ ->
        assertEquals(HttpStatusCode.NotFound, newClient().get("/api/request/nope").status)
    }

    @Test fun floodingGets429() = runApp { _ ->
        val client = newClient()
        repeat(6) { assertEquals(HttpStatusCode.Accepted, client.ask().status) }
        val limited = client.ask()
        assertEquals(HttpStatusCode.TooManyRequests, limited.status)
        assertTrue((limited.headers[HttpHeaders.RetryAfter]?.toLongOrNull() ?: 0L) > 0L)
    }
}

class DiscoveryTest {
    private val clock = FakeClock()
    private val listener = DiscoveryListener(CoroutineScope(Job()), clock, ownId = { "own-instance-1" })

    private fun feed(id: String, name: String, port: Int, sharing: Boolean, ip: String) {
        val bytes = DiscoveryProtocol.encode(id, name, port, sharing)
        listener.handle(bytes, bytes.size, ip)
    }

    @Test fun protocolRoundTrip() {
        val bytes = DiscoveryProtocol.encode("abcdefgh12345", "Pixel 8", 8080, true)
        val decoded = assertNotNull(DiscoveryProtocol.decode(bytes, bytes.size))
        assertEquals(DiscoveryProtocol.Announcement("abcdefgh12345", "Pixel 8", 8080, true), decoded)
    }

    @Test fun namesCannotCarryControlCharacters() {
        val bytes = DiscoveryProtocol.encode("abcdefgh12345", "A\nB\r\nC", 80, false)
        assertEquals("ABC", DiscoveryProtocol.decode(bytes, bytes.size)?.name)
    }

    @Test fun garbageIsRejected() {
        fun bad(text: String) = assertNull(DiscoveryProtocol.decode(text.toByteArray(), text.length), text)
        bad("")
        bad("hello")
        bad("ORANGEDROP/2\nabcdefgh12345\nX\n80\nsend")
        bad("ORANGEDROP/1\nshort\nX\n80\nsend")
        bad("ORANGEDROP/1\nabcdefgh12345\n\n80\nsend")
        bad("ORANGEDROP/1\nabcdefgh12345\nX\n70000\nsend")
        bad("ORANGEDROP/1\nabcdefgh12345\nX\n80\nmaybe")
        assertNull(DiscoveryProtocol.decode(ByteArray(2000), 2000))
    }

    @Test fun listsSharingDevicesSortedByName() {
        feed("device-bbbb-1", "Zeta", 8080, true, "192.168.1.20")
        feed("device-aaaa-1", "alfa", 80, true, "192.168.1.21")
        val found = listener.found.value
        assertEquals(listOf("alfa", "Zeta"), found.map { it.name })
        assertEquals("192.168.1.21", found.first().host)
        assertEquals(80, found.first().port)
    }

    @Test fun ignoresOwnReceivingAndPublicAnnouncements() {
        feed("own-instance-1", "Me", 8080, true, "192.168.1.20")
        feed("device-aaaa-1", "Receiver", 8080, false, "192.168.1.21")
        feed("device-bbbb-1", "Outsider", 8080, true, "8.8.8.8")
        assertTrue(listener.found.value.isEmpty())
    }

    @Test fun devicesDisappearWhenTheyStopAnnouncing() {
        feed("device-aaaa-1", "Phone", 8080, true, "192.168.1.21")
        clock.advance(3_000)
        listener.expire()
        assertEquals(1, listener.found.value.size)
        clock.advance(5_000)
        listener.expire()
        assertTrue(listener.found.value.isEmpty())
    }

    @Test fun repeatedAnnouncementsUpdateInsteadOfDuplicating() {
        feed("device-aaaa-1", "Phone", 8080, true, "192.168.1.21")
        feed("device-aaaa-1", "Phone", 9090, true, "192.168.1.21")
        assertEquals(listOf(9090), listener.found.value.map { it.port })
    }
}
