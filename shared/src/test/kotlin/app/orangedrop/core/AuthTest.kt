package app.orangedrop.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AttemptLimiterTest {
    private val clock = FakeClock()
    private val limiter = AttemptLimiter(maxFailures = 3, windowMs = 60_000, lockMs = 30_000, clock = clock)

    @Test fun locksAfterMaxFailuresAndUnlocksLater() {
        assertNull(limiter.retryAfterSeconds("ip"))
        assertEquals(false, limiter.recordFailure("ip"))
        assertEquals(false, limiter.recordFailure("ip"))
        assertEquals(true, limiter.recordFailure("ip"))
        assertEquals(30L, limiter.retryAfterSeconds("ip"))
        clock.advance(10_000)
        assertEquals(20L, limiter.retryAfterSeconds("ip"))
        clock.advance(20_001)
        assertNull(limiter.retryAfterSeconds("ip"))
    }

    @Test fun keysAreIndependentAndResetClears() {
        repeat(3) { limiter.recordFailure("a") }
        assertNotNull(limiter.retryAfterSeconds("a"))
        assertNull(limiter.retryAfterSeconds("b"))
        limiter.reset("a")
        assertNull(limiter.retryAfterSeconds("a"))
    }

    @Test fun failuresOutsideTheWindowDoNotAccumulate() {
        limiter.recordFailure("ip")
        limiter.recordFailure("ip")
        clock.advance(61_000)
        assertEquals(false, limiter.recordFailure("ip"))
        assertNull(limiter.retryAfterSeconds("ip"))
    }
}

class AuthManagerTest {
    private val clock = FakeClock()
    private var rotations = 0
    private val config = AuthConfig(sessionIdleMs = 60_000, sessionMaxMs = 600_000, maxSessions = 3)
    private val auth = AuthManager(config, clock) { rotations++ }

    @Test fun tokensAndPinHaveExpectedShape() {
        assertTrue(auth.joinToken.length >= 32)
        assertTrue(Regex("^\\d{6}$").matches(auth.pin.value))
    }

    @Test fun correctPinGrantsSessionThatAuthenticates() {
        val granted = assertIs<AuthResult.Granted>(auth.verifyPin(auth.pin.value, "10.0.0.2", "UA"))
        val session = auth.authenticate(granted.sessionToken)
        assertNotNull(session)
        assertEquals("10.0.0.2", session.remoteAddress)
    }

    @Test fun pinWithSpacesIsAccepted() {
        val pin = auth.pin.value
        val spaced = pin.substring(0, 3) + " " + pin.substring(3)
        assertIs<AuthResult.Granted>(auth.verifyPin(spaced, "10.0.0.2", "UA"))
    }

    @Test fun wrongPinIsDeniedThenLockedPerIp() {
        repeat(5) { assertEquals(AuthResult.Denied, auth.verifyPin("000000x", "10.0.0.9", "UA")) }
        val locked = auth.verifyPin("000000x", "10.0.0.9", "UA")
        assertIs<AuthResult.Locked>(locked)
        // even the right PIN is refused while locked
        assertIs<AuthResult.Locked>(auth.verifyPin(auth.pin.value, "10.0.0.9", "UA"))
        // another device is not affected
        assertIs<AuthResult.Granted>(auth.verifyPin(auth.pin.value, "10.0.0.10", "UA"))
    }

    @Test fun globalFailuresRotateThePin() {
        val before = auth.pin.value
        for (i in 0 until 20) auth.verifyPin("bad", "10.1.0.$i", "UA")
        assertEquals(1, rotations)
        assertNotEquals(before, auth.pin.value)
        assertIs<AuthResult.Locked>(auth.verifyPin(auth.pin.value, "10.1.1.1", "UA"))
    }

    @Test fun joinTokenWorksAndWrongTokenDoesNot() {
        assertIs<AuthResult.Granted>(auth.joinWithToken(auth.joinToken, "10.0.0.2", "UA"))
        assertEquals(AuthResult.Denied, auth.joinWithToken("nope", "10.0.0.3", "UA"))
    }

    @Test fun sessionsExpireWhenIdle() {
        val granted = assertIs<AuthResult.Granted>(auth.joinWithToken(auth.joinToken, "10.0.0.2", "UA"))
        clock.advance(59_000)
        assertNotNull(auth.authenticate(granted.sessionToken)) // refreshes idle timer
        clock.advance(59_000)
        assertNotNull(auth.authenticate(granted.sessionToken))
        clock.advance(61_000)
        assertNull(auth.authenticate(granted.sessionToken))
    }

    @Test fun sessionsHaveAnAbsoluteLifetime() {
        val granted = assertIs<AuthResult.Granted>(auth.joinWithToken(auth.joinToken, "10.0.0.2", "UA"))
        repeat(11) {
            clock.advance(55_000)
            auth.authenticate(granted.sessionToken)
        }
        assertNull(auth.authenticate(granted.sessionToken))
    }

    @Test fun oldestSessionIsEvictedAtTheCap() {
        val tokens = (1..4).map {
            assertIs<AuthResult.Granted>(auth.joinWithToken(auth.joinToken, "10.0.0.$it", "UA")).sessionToken
        }
        assertNull(auth.authenticate(tokens[0]))
        assertNotNull(auth.authenticate(tokens[3]))
    }

    @Test fun logoutAndResetRevokeSessions() {
        val a = assertIs<AuthResult.Granted>(auth.joinWithToken(auth.joinToken, "10.0.0.2", "UA")).sessionToken
        val b = assertIs<AuthResult.Granted>(auth.joinWithToken(auth.joinToken, "10.0.0.3", "UA")).sessionToken
        auth.logout(a)
        assertNull(auth.authenticate(a))
        val oldJoin = auth.joinToken
        val oldPin = auth.pin.value
        auth.resetCredentials()
        assertNull(auth.authenticate(b))
        assertNotEquals(oldJoin, auth.joinToken)
        assertNotEquals(oldPin, auth.pin.value)
    }

    @Test fun garbageCookiesAreRejected() {
        assertNull(auth.authenticate(null))
        assertNull(auth.authenticate(""))
        assertNull(auth.authenticate("x".repeat(1000)))
        assertNull(auth.authenticate("not-a-session"))
    }

    @Test fun activeDevicesCountsRecentSessionsOnly() {
        val a = assertIs<AuthResult.Granted>(auth.joinWithToken(auth.joinToken, "10.0.0.2", "UA")).sessionToken
        assertIs<AuthResult.Granted>(auth.joinWithToken(auth.joinToken, "10.0.0.3", "UA"))
        assertEquals(2, auth.activeDevices(15_000))
        clock.advance(20_000)
        auth.authenticate(a)
        assertEquals(1, auth.activeDevices(15_000))
    }
}
