package app.orangedrop.core

import java.io.File

data class AuthConfig(
    val sessionIdleMs: Long = 30L * 60_000,
    val sessionMaxMs: Long = 8L * 3_600_000,
    val maxSessions: Int = 16,
    val pinDigits: Int = 6,
    val pinMaxFailuresPerIp: Int = 5,
    val pinLockMsPerIp: Long = 5L * 60_000,
    val pinMaxFailuresGlobal: Int = 20,
    val pinGlobalLockMs: Long = 60_000,
    /** How long an access request waits for the host to tap Allow/Deny. */
    val requestTtlMs: Long = 90_000,
    val maxPendingRequests: Int = 5,
)

data class ServerConfig(
    /** 0 = pick a free port automatically. */
    val port: Int = 8080,
    /** null = auto-detect the private Wi-Fi/Ethernet address. The server never binds to 0.0.0.0 by default. */
    val bindHost: String? = null,
    val allowDownload: Boolean = true,
    val allowUpload: Boolean = false,
    val saveDir: File? = null,
    val maxUploadBytes: Long = 32L * 1024 * 1024 * 1024,
    /** Auto-stop after this long without authenticated activity or running transfers. 0 = never. */
    val idleTimeoutMs: Long = 15L * 60_000,
    val auth: AuthConfig = AuthConfig(),
) {
    init {
        require(port in 0..65535) { "Invalid port: $port" }
        require(allowDownload || allowUpload) { "Enable at least one of download/upload" }
        require(!allowUpload || saveDir != null) { "saveDir is required when upload is allowed" }
        require(maxUploadBytes > 0) { "maxUploadBytes must be positive" }
        require(idleTimeoutMs >= 0) { "idleTimeoutMs must not be negative" }
    }
}
