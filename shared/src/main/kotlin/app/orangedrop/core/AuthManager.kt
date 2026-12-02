package app.orangedrop.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A browser session. The raw token only exists in the browser cookie; the server keeps its SHA-256. */
data class SessionInfo(
    val keyHash: String,
    val remoteAddress: String,
    val userAgent: String,
    val createdAtMs: Long,
    val lastSeenMs: Long,
)

sealed interface AuthResult {
    data class Granted(val sessionToken: String, val session: SessionInfo) : AuthResult
    data class Locked(val retryAfterSeconds: Long) : AuthResult
    data object Denied : AuthResult
}

/**
 * Two ways in:
 *  - the join link (QR code) carrying a long random token, or
 *  - the short PIN typed by hand, protected by per-IP and global attempt limits.
 * Both end in a random 256-bit session token stored in an HttpOnly cookie.
 */
class AuthManager(
    private val config: AuthConfig,
    private val clock: Clock,
    private val onPinRotated: () -> Unit = {},
) {
    @Volatile
    var joinToken: String = Tokens.randomUrlSafe(24)
        private set

    private val pinState = MutableStateFlow(Tokens.randomPin(config.pinDigits))
    val pin: StateFlow<String> = pinState.asStateFlow()

    private val lock = Any()
    private val sessions = LinkedHashMap<String, SessionInfo>()

    private val perIp = AttemptLimiter(
        config.pinMaxFailuresPerIp, 5L * 60_000, config.pinLockMsPerIp, clock,
    )
    private val global = AttemptLimiter(
        config.pinMaxFailuresGlobal, 10L * 60_000, config.pinGlobalLockMs, clock,
    )

    fun joinWithToken(candidate: String, remoteAddress: String, userAgent: String): AuthResult {
        perIp.retryAfterSeconds(remoteAddress)?.let { return AuthResult.Locked(it) }
        if (Tokens.constantTimeEquals(candidate, joinToken)) {
            perIp.reset(remoteAddress)
            return grant(remoteAddress, userAgent)
        }
        perIp.recordFailure(remoteAddress)
        return AuthResult.Denied
    }

    fun verifyPin(candidate: String, remoteAddress: String, userAgent: String): AuthResult {
        perIp.retryAfterSeconds(remoteAddress)?.let { return AuthResult.Locked(it) }
        global.retryAfterSeconds(GLOBAL_KEY)?.let { return AuthResult.Locked(it) }
        val normalized = candidate.filter { !it.isWhitespace() }
        if (Tokens.constantTimeEquals(normalized, pinState.value)) {
            perIp.reset(remoteAddress)
            return grant(remoteAddress, userAgent)
        }
        perIp.recordFailure(remoteAddress)
        if (global.recordFailure(GLOBAL_KEY)) rotatePin()
        return AuthResult.Denied
    }

    /** Returns the session for a cookie value and refreshes its idle timer, or null if unknown/expired. */
    fun authenticate(sessionToken: String?): SessionInfo? {
        if (sessionToken.isNullOrEmpty() || sessionToken.length > 256) return null
        val key = Tokens.sha256Hex(sessionToken)
        val now = clock.nowMs()
        synchronized(lock) {
            val session = sessions[key] ?: return null
            if (isExpired(session, now)) {
                sessions.remove(key)
                return null
            }
            val refreshed = session.copy(lastSeenMs = now)
            sessions[key] = refreshed
            return refreshed
        }
    }

    fun logout(sessionToken: String?) {
        if (sessionToken.isNullOrEmpty()) return
        synchronized(lock) { sessions.remove(Tokens.sha256Hex(sessionToken)) }
    }

    fun revokeAll() {
        synchronized(lock) { sessions.clear() }
    }

    /** New join link and PIN, all sessions revoked. Called whenever a sharing session starts. */
    fun resetCredentials() {
        revokeAll()
        joinToken = Tokens.randomUrlSafe(24)
        pinState.value = Tokens.randomPin(config.pinDigits)
    }

    /** Sessions that were active within [withinMs] (the web page polls every few seconds). */
    fun activeDevices(withinMs: Long): Int {
        val now = clock.nowMs()
        synchronized(lock) {
            return sessions.values.count { !isExpired(it, now) && now - it.lastSeenMs <= withinMs }
        }
    }

    fun rotatePin() {
        var next = Tokens.randomPin(config.pinDigits)
        while (next == pinState.value) next = Tokens.randomPin(config.pinDigits)
        pinState.value = next
        onPinRotated()
    }

    private fun grant(remoteAddress: String, userAgent: String): AuthResult.Granted {
        val token = Tokens.randomUrlSafe(32)
        val now = clock.nowMs()
        val info = SessionInfo(Tokens.sha256Hex(token), remoteAddress, userAgent.take(300), now, now)
        synchronized(lock) {
            sessions.entries.removeAll { isExpired(it.value, now) }
            sessions[info.keyHash] = info
            while (sessions.size > config.maxSessions) {
                sessions.remove(sessions.keys.first())
            }
        }
        return AuthResult.Granted(token, info)
    }

    private fun isExpired(session: SessionInfo, now: Long): Boolean =
        now - session.lastSeenMs > config.sessionIdleMs || now - session.createdAtMs > config.sessionMaxMs

    private companion object {
        const val GLOBAL_KEY = "pin"
    }
}
