package app.orangedrop.core

import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import java.net.BindException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Lifecycle wrapper used by both the Android service and the desktop app.
 * One instance = one sharing session (own PIN, join link and sessions).
 */
class OrangeServer(
    val config: ServerConfig,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.SYSTEM,
    private val lan: LanProbe = SystemLanProbe,
    hostId: String = "unknown-host",
    trust: TrustedDevices? = null,
) {
    internal val core = ServerCore(config, clock, hostId = hostId, trust = trust)

    val shares: ShareRegistry get() = core.shares
    val tracker: TransferTracker get() = core.tracker
    val events: SharedFlow<ServerEvent> get() = core.events

    /** Devices waiting for the host to allow or deny them. */
    val accessRequests: StateFlow<List<AccessRequest>> get() = core.auth.pendingRequests

    fun answerAccess(id: String, allow: Boolean, remember: Boolean = false): Boolean =
        core.auth.decide(id, allow, remember)

    /** Disconnects one device (its next request is refused). */
    fun revokeSession(id: String): Boolean {
        val revoked = core.auth.revokeSession(id)
        if (revoked) publishStatus()
        return revoked
    }

    private val statusState = MutableStateFlow(ServerStatus())
    val status: StateFlow<ServerStatus> = statusState.asStateFlow()

    private val mutex = Mutex()
    private var engine: EmbeddedServer<*, *>? = null
    private var ticker: Job? = null
    private var joinWatcher: Job? = null
    private var host: String? = null
    private var port: Int = 0

    suspend fun start(): ServerStatus = mutex.withLock {
        check(statusState.value.phase == ServerPhase.STOPPED) { "Server is already running" }
        statusState.value = ServerStatus(phase = ServerPhase.STARTING)
        core.auth.resetCredentials()

        val bindHost = config.bindHost ?: lan.bestAddress()
        if (bindHost == null) {
            statusState.value = ServerStatus(lastStopReason = StopReason.ERROR)
            throw ServerStartException.NoNetwork()
        }

        core.allowedHosts = setOf(bindHost.lowercase(), "127.0.0.1", "localhost")
        val server = embeddedServer(CIO, host = bindHost, port = config.port) { orangeModule(core) }
        try {
            withContext(Dispatchers.IO) { server.start(wait = false) }
        } catch (e: Throwable) {
            statusState.value = ServerStatus(lastStopReason = StopReason.ERROR)
            if (e is CancellationException) throw e
            val bindFailure = generateSequence(e) { it.cause }.any { it is BindException }
            throw if (bindFailure) ServerStartException.PortInUse(config.port) else ServerStartException.Failed(e)
        }

        val actualPort = if (config.port != 0) {
            config.port
        } else {
            server.engine.resolvedConnectors().first().port
        }

        engine = server
        host = bindHost
        port = actualPort
        core.touch()
        publishStatus()
        ticker = scope.launch { watchdog() }
        // The QR code changes after every use; show the new one at once.
        joinWatcher = scope.launch { core.auth.joinTokenFlow.collect { publishStatus() } }
        statusState.value
    }

    suspend fun stop(reason: StopReason = StopReason.USER) {
        mutex.withLock { stopLocked(reason) }
    }

    private suspend fun stopLocked(reason: StopReason) {
        val server = engine ?: return
        engine = null
        joinWatcher?.cancel()
        joinWatcher = null
        withContext(NonCancellable) {
            core.tracker.cancelAll()
            core.shares.clear()
            core.auth.revokeAll()
            withContext(Dispatchers.IO) {
                server.stop(gracePeriodMillis = 300, timeoutMillis = 2_000)
            }
            statusState.value = ServerStatus(lastStopReason = reason)
        }
        ticker?.cancel()
        ticker = null
    }

    /** Every 2 s: refresh status, drop stalled transfers, detect Wi-Fi loss and idle timeout. */
    private suspend fun watchdog() {
        while (scope.isActive && statusState.value.phase == ServerPhase.RUNNING) {
            delay(WATCHDOG_INTERVAL_MS)
            core.tracker.reapStale(STALL_TIMEOUT_MS)
            core.auth.expirePending()

            val currentHost = host
            if (currentHost != null && !lan.isPresent(currentHost)) {
                stop(StopReason.NETWORK_LOST)
                return
            }
            val idle = config.idleTimeoutMs
            if (idle > 0 && clock.nowMs() - core.lastActivityMs > idle && core.tracker.active.value.isEmpty()) {
                stop(StopReason.IDLE_TIMEOUT)
                return
            }
            publishStatus()
        }
    }

    private fun publishStatus() {
        if (engine == null) return
        val h = host ?: return
        val sessions = core.auth.connectedSessions(ACTIVE_WINDOW_MS)
        val url = "http://$h:$port"
        statusState.value = ServerStatus(
            phase = ServerPhase.RUNNING,
            host = h,
            port = port,
            url = url,
            joinUrl = "$url/j/${core.auth.joinToken}",
            pin = core.auth.pin.value,
            connectedDevices = sessions.size,
            sessions = sessions,
        )
    }

    private companion object {
        const val WATCHDOG_INTERVAL_MS = 2_000L
        const val STALL_TIMEOUT_MS = 60_000L
        const val ACTIVE_WINDOW_MS = 15_000L
    }
}
