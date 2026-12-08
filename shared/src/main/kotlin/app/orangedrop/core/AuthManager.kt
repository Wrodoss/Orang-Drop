package app.orangedrop.core

import java.security.GeneralSecurityException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A browser or app session. The raw token only exists in the cookie; the server keeps its SHA-256. */
data class SessionInfo(
    val keyHash: String,
    val remoteAddress: String,
    val userAgent: String,
    val createdAtMs: Long,
    val lastSeenMs: Long,
    val label: String = "",
)

/** A connected device as shown to the host, who can disconnect it. */
data class ConnectedDevice(val id: String, val label: String, val address: String, val lastSeenMs: Long)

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

/** A returning device's proof that it owns the key the host remembered it with. */
class TrustProof(val ref: String, val nonce: String, val proof: String)

/** What the device needs to finish the key exchange after the host chose "remember". */
data class TrustGrant(val ref: String, val hostPublicKey: String)

sealed interface RequestPoll {
    data object Pending : RequestPoll

    /** [trust] is set when the host chose "remember"; [hostProof] when the device was recognised by its key. */
    data class Approved(val granted: AuthResult.Granted, val trust: TrustGrant?, val hostProof: String?) : RequestPoll
    data object Denied : RequestPoll
    data object Unknown : RequestPoll
}

/**
 * Three ways in:
 *  - the join link (QR code): a long random token that is replaced as soon as it has been used,
 *  - the short PIN typed by hand, protected by per-IP and global attempt limits,
 *  - an access request that the host approves with one tap (or a remembered device proves itself).
 * All end in a random 256-bit session token stored in an HttpOnly cookie, tied to the client's address.
 */
class AuthManager(
    private val config: AuthConfig,
    private val clock: Clock,
    private val trust: TrustedDevices? = null,
    private val onPinRotated: () -> Unit = {},
) {
    private val joinTokenState = MutableStateFlow(Tokens.randomUrlSafe(24))

    /** The current QR join token. Single use: every successful join replaces it. */
    val joinToken: String get() = joinTokenState.value
    val joinTokenFlow: StateFlow<String> = joinTokenState.asStateFlow()

    private val pinState = MutableStateFlow(Tokens.randomPin(config.pinDigits))
    val pin: StateFlow<String> = pinState.asStateFlow()

    private enum class Decision { PENDING, APPROVED, DENIED }

    private class PendingRequest(
        val request: AccessRequest,
        val userAgent: String,
        val clientPublicKey: String?,
        var decision: Decision = Decision.PENDING,
        var granted: AuthResult.Granted? = null,
        var trustGrant: TrustGrant? = null,
        var hostProof: String? = null,
    )

    private class Challenge(val address: String, val createdAt: Long)

    private val lock = Any()
    private val sessions = LinkedHashMap<String, SessionInfo>()
    private val pending = LinkedHashMap<String, PendingRequest>()
    private val challenges = LinkedHashMap<String, Challenge>()

    private val perIp = AttemptLimiter(config.pinMaxFailuresPerIp, 5L * 60_000, config.pinLockMsPerIp, clock)
    private val global = AttemptLimiter(config.pinMaxFailuresGlobal, 10L * 60_000, config.pinGlobalLockMs, clock)
    private val requestLimiter = AttemptLimiter(6, 60_000, 120_000, clock)
    private val challengeLimiter = AttemptLimiter(40, 60_000, 60_000, clock)

    /** Three denials from one device block it for ten minutes, so a nuisance cannot spam the prompt. */
    private val denyLimiter = AttemptLimiter(3, 10L * 60_000, 10L * 60_000, clock)

    private val pendingState = MutableStateFlow<List<AccessRequest>>(emptyList())

    /** Requests waiting for the host's answer, oldest first. */
    val pendingRequests: StateFlow<List<AccessRequest>> = pendingState.asStateFlow()

    // ---- join link and PIN --------------------------------------------------------------------

    fun joinWithToken(candidate: String, remoteAddress: String, userAgent: String): AuthResult {
        perIp.retryAfterSeconds(remoteAddress)?.let { return AuthResult.Locked(it) }
        if (Tokens.constantTimeEquals(candidate, joinToken)) {
            perIp.reset(remoteAddress)
            val granted = grant(remoteAddress, userAgent, null)
            joinTokenState.value = Tokens.randomUrlSafe(24) // a photographed QR code is dead once used
            return granted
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
            return grant(remoteAddress, userAgent, null)
        }
        perIp.recordFailure(remoteAddress)
        if (global.recordFailure(GLOBAL_KEY)) rotatePin()
        return AuthResult.Denied
    }

    // ---- sessions -----------------------------------------------------------------------------

    /**
     * Returns the session for a cookie value and refreshes its idle timer, or null if unknown or expired.
     * With [remoteAddress] the cookie only works from the address it was issued to, so a cookie
     * sniffed on the Wi-Fi is useless from another device.
     */
    fun authenticate(sessionToken: String?, remoteAddress: String? = null): SessionInfo? {
        if (sessionToken.isNullOrEmpty() || sessionToken.length > 256) return null
        val key = Tokens.sha256Hex(sessionToken)
        val now = clock.nowMs()
        synchronized(lock) {
            val session = sessions[key] ?: return null
            if (isExpired(session, now)) {
                sessions.remove(key)
                return null
            }
            if (remoteAddress != null && session.remoteAddress != remoteAddress) return null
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
            challenges.clear()
            publishPendingLocked()
        }
    }

    /** New join link and PIN, all sessions revoked. Called whenever a sharing session starts. */
    fun resetCredentials() {
        revokeAll()
        joinTokenState.value = Tokens.randomUrlSafe(24)
        pinState.value = Tokens.randomPin(config.pinDigits)
    }

    /** Sessions that were active within [withinMs] (the web page polls every few seconds). */
    fun activeDevices(withinMs: Long): Int = connectedSessions(withinMs).size

    fun connectedSessions(withinMs: Long): List<ConnectedDevice> {
        val now = clock.nowMs()
        synchronized(lock) {
            return sessions.values
                .filter { !isExpired(it, now) && now - it.lastSeenMs <= withinMs }
                .sortedByDescending { it.lastSeenMs }
                .map {
                    ConnectedDevice(
                        id = it.keyHash.take(ID_LENGTH),
                        label = it.label.ifEmpty { DeviceLabel.fromUserAgent(it.userAgent) },
                        address = it.remoteAddress,
                        lastSeenMs = it.lastSeenMs,
                    )
                }
        }
    }

    /** Ends one device's session (the host tapped "Odłącz"). */
    fun revokeSession(id: String): Boolean {
        if (id.length < MIN_ID_LENGTH) return false
        synchronized(lock) {
            val key = sessions.keys.firstOrNull { it.startsWith(id) } ?: return false
            sessions.remove(key)
            return true
        }
    }

    fun rotatePin() {
        var next = Tokens.randomPin(config.pinDigits)
        while (next == pinState.value) next = Tokens.randomPin(config.pinDigits)
        pinState.value = next
        onPinRotated()
    }

    // ---- one-time challenges for remembered devices --------------------------------------------

    /** A fresh one-time value a returning device must sign. Bound to its address, valid for 30 seconds. */
    fun newChallenge(remoteAddress: String): String? {
        if (challengeLimiter.retryAfterSeconds(remoteAddress) != null) return null
        challengeLimiter.recordFailure(remoteAddress)
        val now = clock.nowMs()
        val nonce = Tokens.randomUrlSafe(18)
        synchronized(lock) {
            challenges.entries.removeAll { now - it.value.createdAt > CHALLENGE_TTL_MS }
            while (challenges.size >= MAX_CHALLENGES) challenges.remove(challenges.keys.first())
            challenges[nonce] = Challenge(remoteAddress, now)
        }
        return nonce
    }

    private fun consumeChallenge(nonce: String, address: String): Boolean {
        val now = clock.nowMs()
        synchronized(lock) {
            val challenge = challenges.remove(nonce) ?: return false
            return challenge.address == address && now - challenge.createdAt <= CHALLENGE_TTL_MS
        }
    }

    // ---- access requests ----------------------------------------------------------------------

    /**
     * A device asks to be let in. Rate limited per address; one open request per device.
     * With a valid [proof] (a remembered device) it is let in at once, without a prompt.
     * With [clientPublicKey] the host can later choose "remember" and derive a shared key.
     */
    fun requestAccess(
        remoteAddress: String,
        userAgent: String,
        deviceName: String?,
        proof: TrustProof? = null,
        clientPublicKey: String? = null,
    ): RequestResult {
        requestLimiter.retryAfterSeconds(remoteAddress)?.let { return RequestResult.Locked(it) }
        denyLimiter.retryAfterSeconds(remoteAddress)?.let { return RequestResult.Locked(it) }
        requestLimiter.recordFailure(remoteAddress)
        val now = clock.nowMs()
        synchronized(lock) {
            expirePendingLocked(now)

            var remembered: TrustedDevice? = null
            var hostProof: String? = null
            if (trust != null && proof != null && consumeChallenge(proof.nonce, remoteAddress)) {
                val device = trust.find(proof.ref)
                val key = device?.let { decodeKey(it.keyB64) }
                if (device != null && key != null &&
                    Tokens.constantTimeEquals(TrustCrypto.proof(key, proof.nonce), proof.proof)
                ) {
                    remembered = device
                    hostProof = TrustCrypto.hostProof(key, proof.nonce)
                }
            }

            pending.entries.removeAll { it.value.request.address == remoteAddress && it.value.decision == Decision.PENDING }
            if (pending.values.count { it.decision == Decision.PENDING } >= config.maxPendingRequests) {
                return RequestResult.Locked(30)
            }
            val id = Tokens.randomUrlSafe(16)
            val label = remembered?.name ?: cleanLabel(deviceName) ?: DeviceLabel.fromUserAgent(userAgent)
            val entry = PendingRequest(
                AccessRequest(id, label, remoteAddress, now),
                userAgent.take(300),
                clientPublicKey?.takeIf { it.length <= MAX_PUBLIC_KEY_CHARS },
            )
            if (remembered != null) {
                // Recognised by its key: no prompt, the answer is ready at once.
                entry.granted = grant(remoteAddress, userAgent, label)
                entry.decision = Decision.APPROVED
                entry.hostProof = hostProof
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
                entry.granted = grant(entry.request.address, entry.userAgent, entry.request.label)
                entry.decision = Decision.APPROVED
                if (remember) rememberDevice(entry)
            } else {
                entry.decision = Decision.DENIED
                denyLimiter.recordFailure(entry.request.address)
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
                    RequestPoll.Approved(entry.granted!!, entry.trustGrant, entry.hostProof)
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

    // ---- internals ----------------------------------------------------------------------------

    /** Derives the shared key from the device's public key; if anything is off, the device is just not remembered. */
    private fun rememberDevice(entry: PendingRequest) {
        val devices = trust ?: return
        val clientKey = entry.clientPublicKey ?: return
        try {
            val peer = TrustCrypto.fromB64(clientKey)
            val own = TrustCrypto.newKeyPair()
            val key = TrustCrypto.deriveKey(own, peer)
            val device = devices.add(entry.request.label, key)
            entry.trustGrant = TrustGrant(device.id, TrustCrypto.toB64(own.publicEncoded))
        } catch (e: GeneralSecurityException) {
            // not remembered
        } catch (e: IllegalArgumentException) {
            // not remembered
        }
    }

    private fun decodeKey(encoded: String): ByteArray? = try {
        TrustCrypto.fromB64(encoded)
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun grant(remoteAddress: String, userAgent: String, label: String?): AuthResult.Granted {
        val token = Tokens.randomUrlSafe(32)
        val now = clock.nowMs()
        val info = SessionInfo(
            keyHash = Tokens.sha256Hex(token),
            remoteAddress = remoteAddress,
            userAgent = userAgent.take(300),
            createdAtMs = now,
            lastSeenMs = now,
            label = label ?: DeviceLabel.fromUserAgent(userAgent),
        )
        synchronized(lock) {
            sessions.entries.removeAll { isExpired(it.value, now) }
            sessions[info.keyHash] = info
            while (sessions.size > config.maxSessions) {
                sessions.remove(sessions.keys.first())
            }
        }
        return AuthResult.Granted(token, info)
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

    private fun isExpired(session: SessionInfo, now: Long): Boolean =
        now - session.lastSeenMs > config.sessionIdleMs || now - session.createdAtMs > config.sessionMaxMs

    private companion object {
        const val GLOBAL_KEY = "pin"
        const val ID_LENGTH = 16
        const val MIN_ID_LENGTH = 8
        const val CHALLENGE_TTL_MS = 30_000L
        const val MAX_CHALLENGES = 200
        const val MAX_PUBLIC_KEY_CHARS = 400
    }
}
