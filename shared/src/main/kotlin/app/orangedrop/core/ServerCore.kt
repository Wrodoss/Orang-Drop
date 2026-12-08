package app.orangedrop.core

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

sealed interface ServerEvent {
    /** Another device opened the page and passed authentication. */
    data class DeviceJoined(val label: String, val address: String, val viaQr: Boolean) : ServerEvent

    data class FileReceived(
        val name: String,
        val sizeBytes: Long,
        val file: java.io.File,
        val relativePath: String,
    ) : ServerEvent

    /** The PIN was replaced because of too many wrong guesses. */
    data object PinRotated : ServerEvent
}

/** Everything the HTTP layer needs, kept separate from the engine so routes can be tested in-process. */
internal class ServerCore(
    val config: ServerConfig,
    val clock: Clock = Clock.SYSTEM,
    val clientFilter: (String) -> Boolean = PrivateNetwork::isAllowedClient,
    /** Stable id of this installation, shown on /api/hello so clients can recognise the host. */
    val hostId: String = "unknown-host",
    trust: TrustedDevices? = null,
) {
    private val eventFlow = MutableSharedFlow<ServerEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<ServerEvent> = eventFlow.asSharedFlow()

    val auth = AuthManager(config.auth, clock, trust) { eventFlow.tryEmit(ServerEvent.PinRotated) }
    val shares = ShareRegistry()
    val tracker = TransferTracker(clock)
    val uploads: UploadStore? = config.saveDir?.let { UploadStore(it, config.maxUploadBytes) }

    /**
     * Host header values this server answers to (its own address and localhost). Requests for any other
     * name are refused, which stops DNS-rebinding tricks from a web page reaching this server.
     * Empty = no check (used by in-process tests).
     */
    @Volatile
    var allowedHosts: Set<String> = emptySet()

    fun hostAllowed(headerValue: String?): Boolean {
        val allowed = allowedHosts
        if (allowed.isEmpty() || headerValue == null) return true
        val host = headerValue.substringBefore(':').trim().lowercase()
        return host == "localhost" || host in allowed
    }

    @Volatile
    var lastActivityMs: Long = clock.nowMs()
        private set

    fun touch() {
        lastActivityMs = clock.nowMs()
    }

    fun emit(event: ServerEvent) {
        eventFlow.tryEmit(event)
    }
}
