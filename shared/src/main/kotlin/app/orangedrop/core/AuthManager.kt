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

/** A device asking the host for access without knowing the code. The host answers with Allow or Deny. */
data class AccessRequest(val id: String, val label: String, val address: String, val createdAtMs: Long)

sealed interface RequestResult {
    data class Created(val id: String, val expiresInSeconds: Long) : RequestResult
    data class Locked(val retryAfterSeconds: Long) : RequestResult
}

sealed interface RequestPoll {
    data object Pending : RequestPoll
    /** [trustToken] is set when the host chose "remember this device"; the device keeps it for next time. */
    data class Approved(val granted: AuthResult.Granted, val trustToken: String?) : RequestPoll
    data object Denied : RequestPoll
    data object Unknown : RequestPoll
}

/**
 * Three ways in:
 *  - the join link (QR code) carrying a long random token, or
 *  - the short PIN typed by hand, protected by per-IP and global attempt limits.
 * or an access request that the host approves with one tap.
 * All end in a random 256-bit session token stored in an HttpOnly cookie.
 */
class AuthManager(
    private val config: AuthConfig,
    private val clock: Clock,
    private val trust: TrustedDevices? = null,
    private val onPinRotated: () -> Unit = {},
) {
    @Volatile
    var joinToken: String = Tokens.randomUrlSafe(24)
        private set

    private val pinState = MutableStateFlow(Tokens.randomPin(config.pinDigits))
    val pin: StateFlow<String> = pinState.asStateFlow()

    private enum class Decision { PENDING, APPROVED, DENIED }

    private class PendingRequest(
        val request: AccessRequest,
        val userAgent: String,
        var decision: Decision = Decision.PENDING,
        var granted: AuthResult.Granted? = null,
        var trustToken: String? = null,
    )

    private val lock = Any()
    private val sessions = LinkedHashMap<String, SessionInfo>()
    private val pending = LinkedHashMap<String, PendingRequest>()
    private val requestLimiter = AttemptLimiter(6, 60_000, 120_000, clock)
    private val pendingState = MutableStateFlow<List<AccessRequest>>(emptyList())

    /** Requests waiting for the host's answer, oldest first. */
    val pendingRequests: StateFlow<List<AccessRequest>> = pendingState.asStateFlow()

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
        synchronized(lock) {
            sessions.clear()
            pending.clear()
            publishPendingLocked()
        }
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

    /** A device asks to be let in. Rate limited per address; one open request per device. */
    fun requestAccess(
        remoteAddress: String,
        userAgent: String,
        deviceName: String?,
        trustToken: String? = null,
    ): RequestResult {
        requestLimiter.retryAfterSeconds(remoteAddress)?.let { return RequestResult.Locked(it) }
        requestLimiter.recordFailure(remoteAddress)
        val now = clock.nowMs()
        synchronized(lock) {
            expirePendingLocked(now)
            pending.entries.removeAll { it.value.request.address == remoteAddress && it.value.decision == Decision.PENDING }
            if (pending.values.count { it.decision == Decision.PENDING } >= config.maxPendingRequests) {
                return RequestResult.Locked(30)
            }
            val id = Tokens.randomUrlSafe(16)
            val remembered = trust?.match(trustToken)
            val label = remembered?.name ?: cleanLabel(deviceName) ?: DeviceLabel.fromUserAgent(userAgent)
            val entry = PendingRequest(AccessRequest(id, label, remoteAddress, now), userAgent.take(300))
            if (remembered != null) {
                // A device the host chose to remember: no prompt, the answer is ready at once.
                entry.granted = grant(remoteAddress, userAgent)
                entry.decision = Decision.APPROVED
            }
            pending[id] = entry
            publishPendingLocked()
            return RequestResult.Created(id, config.requestTtlMs / 1000)
        }
    }

    /** The host's answer. Returns false if the request is unknown, expired or already answered. */
    fun decide(id: String, approve: Boolean, remember: Boolean = false): Boolean {
        val now = clock.nowMs()
        synchronized(lock) {
            expirePendingLocked(now)
            val entry = pending[id] ?: return false
            if (entry.decision != Decision.PENDING) return false
            if (approve) {
                entry.granted = grant(entry.request.address, entry.userAgent)
                entry.decision = Decision.APPROVED
                if (remember && trust != null) entry.trustToken = trust.add(entry.request.label)
            } else {
                entry.decision = Decision.DENIED
            }
            publishPendingLocked()
            return true
        }
    }

    /** Polled by the requesting device. An approved answer is handed out once, only to the same address. */
    fun pollRequest(id: String, remoteAddress: String): RequestPoll {
        val now = clock.nowMs()
        synchronized(lock) {
            expirePendingLocked(now)
            val entry = pending[id] ?: return RequestPoll.Unknown
            if (entry.request.address != remoteAddress) return RequestPoll.Unknown
            return when (entry.decision) {
                Decision.PENDING -> RequestPoll.Pending
                Decision.APPROVED -> {
                    pending.remove(id)
                    RequestPoll.Approved(entry.granted!!, entry.trustToken)
                }
                Decision.DENIED -> {
                    pending.remove(id)
                    RequestPoll.Denied
                }
            }
        }
    }

    /** Drops requests nobody answered in time. Called periodically by the server. */
    fun expirePending() {
        synchronized(lock) { expirePendingLocked(clock.nowMs()) }
    }

    private fun expirePendingLocked(now: Long) {
        val removed = pending.entries.removeAll { now - it.value.request.createdAtMs > config.requestTtlMs }
        if (removed) publishPendingLocked()
    }

    private fun publishPendingLocked() {
        pendingState.value = pending.values.filter { it.decision == Decision.PENDING }.map { it.request }
    }

    private fun cleanLabel(name: String?): String? =
        name?.filter { !it.isISOControl() }?.trim()?.take(40)?.takeIf { it.isNotEmpty() }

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
