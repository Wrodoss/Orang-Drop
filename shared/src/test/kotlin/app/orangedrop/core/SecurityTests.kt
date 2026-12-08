package app.orangedrop.core

import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class TrustCryptoTest {
    @Test fun bothSidesDeriveTheSameKey() {
        val a = TrustCrypto.newKeyPair()
        val b = TrustCrypto.newKeyPair()
        val keyA = TrustCrypto.deriveKey(a, b.publicEncoded)
        val keyB = TrustCrypto.deriveKey(b, a.publicEncoded)
        assertContentEquals(keyA, keyB)
        assertEquals(32, keyA.size)
    }

    @Test fun differentPairsGiveDifferentKeys() {
        val a = TrustCrypto.newKeyPair()
        val k1 = TrustCrypto.deriveKey(a, TrustCrypto.newKeyPair().publicEncoded)
        val k2 = TrustCrypto.deriveKey(a, TrustCrypto.newKeyPair().publicEncoded)
        assertFalse(k1.contentEquals(k2))
    }

    @Test fun malformedPeerKeysAreRejected() {
        val a = TrustCrypto.newKeyPair()
        assertFailsWith<Exception> { TrustCrypto.deriveKey(a, ByteArray(10) { 1 }) }
        assertFailsWith<IllegalArgumentException> { TrustCrypto.deriveKey(a, ByteArray(0)) }
        assertFailsWith<IllegalArgumentException> { TrustCrypto.deriveKey(a, ByteArray(500)) }
    }

    @Test fun proofsDependOnKeyAndNonceAndRole() {
        val key = ByteArray(32) { it.toByte() }
        val other = ByteArray(32) { (it + 1).toByte() }
        assertEquals(TrustCrypto.proof(key, "n1"), TrustCrypto.proof(key, "n1"))
        assertNotEquals(TrustCrypto.proof(key, "n1"), TrustCrypto.proof(key, "n2"))
        assertNotEquals(TrustCrypto.proof(key, "n1"), TrustCrypto.proof(other, "n1"))
        assertNotEquals(TrustCrypto.proof(key, "n1"), TrustCrypto.hostProof(key, "n1"))
        assertEquals(64, TrustCrypto.proof(key, "n1").length)
    }
}

class AuthSecurityTest {
    private val clock = FakeClock()
    private val trust = TrustedDevices(MemoryStore(), clock)
    private val auth = AuthManager(AuthConfig(), clock, trust)

    private fun create(address: String = "10.0.0.2", proof: TrustProof? = null, pub: String? = null): String =
        assertIs<RequestResult.Created>(auth.requestAccess(address, "UA", "Pixel", proof, pub)).id

    /** Runs the whole "remember this device" exchange and returns what the device ends up holding. */
    private fun rememberADevice(address: String = "10.0.0.2"): Pair<TrustGrant, ByteArray> {
        val device = TrustCrypto.newKeyPair()
        val id = create(address, pub = TrustCrypto.toB64(device.publicEncoded))
        assertTrue(auth.decide(id, approve = true, remember = true))
        val approved = assertIs<RequestPoll.Approved>(auth.pollRequest(id, address))
        val grant = assertNotNull(approved.trust)
        return grant to TrustCrypto.deriveKey(device, TrustCrypto.fromB64(grant.hostPublicKey))
    }

    // ---- sessions ----

    @Test fun aSessionOnlyWorksFromTheAddressItWasIssuedTo() {
        val granted = assertIs<AuthResult.Granted>(auth.joinWithToken(auth.joinToken, "10.0.0.2", "UA"))
        assertNotNull(auth.authenticate(granted.sessionToken, "10.0.0.2"))
        assertNull(auth.authenticate(granted.sessionToken, "10.0.0.3"))
        assertNotNull(auth.authenticate(granted.sessionToken, "10.0.0.2")) // the owner is not logged out by the attempt
    }

    @Test fun theJoinLinkDiesAfterOneUse() {
        val first = auth.joinToken
        assertIs<AuthResult.Granted>(auth.joinWithToken(first, "10.0.0.2", "UA"))
        assertNotEquals(first, auth.joinToken)
        assertEquals(auth.joinToken, auth.joinTokenFlow.value)
        assertEquals(AuthResult.Denied, auth.joinWithToken(first, "10.0.0.3", "UA"))
        assertIs<AuthResult.Granted>(auth.joinWithToken(auth.joinToken, "10.0.0.3", "UA"))
    }

    @Test fun hostSeesWhoIsConnectedAndCanDisconnectThem() {
        val a = assertIs<AuthResult.Granted>(auth.joinWithToken(auth.joinToken, "10.0.0.2", "UA"))
        assertIs<AuthResult.Granted>(auth.verifyPin(auth.pin.value, "10.0.0.3", "UA"))
        val list = auth.connectedSessions(15_000)
        assertEquals(2, list.size)
        assertTrue(list.all { it.label.isNotEmpty() })
        assertEquals(setOf("10.0.0.2", "10.0.0.3"), list.map { it.address }.toSet())

        val target = list.first { it.address == "10.0.0.2" }
        assertTrue(auth.revokeSession(target.id))
        assertNull(auth.authenticate(a.sessionToken, "10.0.0.2"))
        assertEquals(1, auth.connectedSessions(15_000).size)
        assertFalse(auth.revokeSession("short"))
        assertFalse(auth.revokeSession("0".repeat(16)))
    }

    // ---- nuisance requests ----

    @Test fun threeDenialsBlockADeviceForTenMinutes() {
        repeat(3) { assertTrue(auth.decide(create("10.0.0.5"), approve = false)) }
        assertIs<RequestResult.Locked>(auth.requestAccess("10.0.0.5", "UA", "x"))
        assertIs<RequestResult.Created>(auth.requestAccess("10.0.0.6", "UA", "x"))
        clock.advance(601_000)
        assertIs<RequestResult.Created>(auth.requestAccess("10.0.0.5", "UA", "x"))
    }

    // ---- remembered devices ----

    @Test fun challengesAreSingleUseAddressBoundAndShortLived() {
        val nonce = assertNotNull(auth.newChallenge("10.0.0.2"))
        assertNotEquals(nonce, auth.newChallenge("10.0.0.2"))

        val (grant, key) = rememberADevice("10.0.0.2")
        val good = assertNotNull(auth.newChallenge("10.0.0.2"))
        val proof = TrustCrypto.proof(key, good)

        // used from another address: refused, falls back to a normal prompt
        create("10.0.0.9", proof = TrustProof(grant.ref, good, proof))
        assertEquals(1, auth.pendingRequests.value.size)

        // the challenge is gone for everybody now
        val second = create("10.0.0.2", proof = TrustProof(grant.ref, good, proof))
        assertEquals(2, auth.pendingRequests.value.size)
        assertTrue(auth.decide(second, approve = false))

        // an old challenge is useless
        val stale = assertNotNull(auth.newChallenge("10.0.0.2"))
        clock.advance(31_000)
        create("10.0.0.2", proof = TrustProof(grant.ref, stale, TrustCrypto.proof(key, stale)))
        assertTrue(auth.pendingRequests.value.any { it.address == "10.0.0.2" })
    }

    @Test fun aRememberedDeviceProvesItselfWithoutSendingAnySecret() {
        val (grant, key) = rememberADevice()
        assertEquals(TrustCrypto.toB64(key), trust.find(grant.ref)?.keyB64) // both sides hold the same key

        val nonce = assertNotNull(auth.newChallenge("10.0.0.2"))
        val id = create("10.0.0.2", proof = TrustProof(grant.ref, nonce, TrustCrypto.proof(key, nonce)))
        assertTrue(auth.pendingRequests.value.isEmpty(), "no prompt for a remembered device")
        val approved = assertIs<RequestPoll.Approved>(auth.pollRequest(id, "10.0.0.2"))
        assertEquals(TrustCrypto.hostProof(key, nonce), approved.hostProof)
        assertNotNull(auth.authenticate(approved.granted.sessionToken, "10.0.0.2"))
    }

    @Test fun aWrongKeyOrAForgottenDeviceStillNeedsAnAnswer() {
        val (grant, key) = rememberADevice()

        val n1 = assertNotNull(auth.newChallenge("10.0.0.3"))
        create("10.0.0.3", proof = TrustProof(grant.ref, n1, TrustCrypto.proof(ByteArray(32) { 9 }, n1)))
        assertEquals(1, auth.pendingRequests.value.size)

        trust.forget(grant.ref)
        val n2 = assertNotNull(auth.newChallenge("10.0.0.2"))
        create("10.0.0.2", proof = TrustProof(grant.ref, n2, TrustCrypto.proof(key, n2)))
        assertEquals(2, auth.pendingRequests.value.size)
    }

    @Test fun rememberingWithoutAUsableKeyStillAllowsTheDevice() {
        val id = create("10.0.0.2", pub = "not-base64!!")
        assertTrue(auth.decide(id, approve = true, remember = true))
        val approved = assertIs<RequestPoll.Approved>(auth.pollRequest(id, "10.0.0.2"))
        assertNull(approved.trust)
        assertTrue(trust.devices.value.isEmpty())
    }

    @Test fun plainAllowNeverRemembers() {
        val device = TrustCrypto.newKeyPair()
        val id = create("10.0.0.2", pub = TrustCrypto.toB64(device.publicEncoded))
        assertTrue(auth.decide(id, approve = true))
        assertNull(assertIs<RequestPoll.Approved>(auth.pollRequest(id, "10.0.0.2")).trust)
        assertTrue(trust.devices.value.isEmpty())
    }
}

class SecurityRoutesTest {
    private val clock = FakeClock()

    private fun runApp(configure: (ServerCore) -> Unit = {}, block: suspend ApplicationTestBuilder.(ServerCore) -> Unit) =
        testApplication {
            val core = ServerCore(ServerConfig(port = 0), clock, clientFilter = { true })
            configure(core)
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

    @Test fun requestsForOtherHostNamesAreRefused() = runApp(configure = { it.allowedHosts = setOf("192.168.1.5") }) { _ ->
        val client = newClient()
        assertEquals(HttpStatusCode.Forbidden, client.get("/") { header(HttpHeaders.Host, "evil.example") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/hello") { header(HttpHeaders.Host, "attacker.test:80") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/") { header(HttpHeaders.Host, "192.168.1.5") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/") { header(HttpHeaders.Host, "192.168.1.5:8080") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/") { header(HttpHeaders.Host, "localhost") }.status)
    }

    @Test fun hostCheckAcceptsEverythingWhenNoHostsAreConfigured() {
        val core = ServerCore(ServerConfig(port = 0), clock)
        assertTrue(core.hostAllowed("anything.example"))
        core.allowedHosts = setOf("10.0.0.1")
        assertFalse(core.hostAllowed("anything.example"))
        assertTrue(core.hostAllowed("10.0.0.1:80"))
        assertTrue(core.hostAllowed(null))
    }

    @Test fun challengeIsPublicSingleUseAndRateLimited() = runApp { _ ->
        val client = newClient()
        val first = client.get("/api/challenge")
        assertEquals(HttpStatusCode.OK, first.status)
        val nonce = Json.parseToJsonElement(first.bodyAsText()).jsonObject["nonce"]?.jsonPrimitive?.content
        assertTrue(nonce.orEmpty().length >= 16)
        var limited = false
        repeat(60) { if (client.get("/api/challenge").status == HttpStatusCode.TooManyRequests) limited = true }
        assertTrue(limited, "a flood of challenges must be limited")
    }

    @Test fun speedTestNeedsASessionAndSendsTheRequestedAmount() = runApp { core ->
        assertEquals(HttpStatusCode.Unauthorized, newClient().get("/api/speedtest?mb=1").status)
        val client = signedIn(core)
        val reply = client.get("/api/speedtest?mb=1")
        assertEquals(HttpStatusCode.OK, reply.status)
        assertEquals(1024 * 1024, reply.bodyAsBytes().size)
    }

    @Test fun securityHeadersArePresent() = runApp { _ ->
        val reply = newClient().get("/")
        assertEquals("same-origin", reply.headers["Cross-Origin-Opener-Policy"])
        assertTrue(reply.headers["Permissions-Policy"].orEmpty().contains("camera=()"))
        assertEquals("no-referrer", reply.headers["Referrer-Policy"])
    }
}
