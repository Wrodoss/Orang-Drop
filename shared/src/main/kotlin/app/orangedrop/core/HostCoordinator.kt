package app.orangedrop.core

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class HostMode { SEND, RECEIVE }

data class HostSettings(
    val port: Int = 8080,
    /** Minutes without activity before the server stops itself. 0 = never. */
    val idleMinutes: Int = 15,
    val saveDir: File,
)

/** A file that finished uploading into the save folder. */
data class ReceivedFile(val file: File, val relativePath: String, val sizeBytes: Long)

/** Everything a UI needs, in one immutable object. */
data class HostSnapshot(
    val phase: ServerPhase = ServerPhase.STOPPED,
    val mode: HostMode? = null,
    val status: ServerStatus = ServerStatus(),
    val files: List<SharedFile> = emptyList(),
    val active: List<TransferInfo> = emptyList(),
    /** Newest first, including transfers from earlier sessions of this app run. */
    val history: List<TransferInfo> = emptyList(),
    val networkIp: String? = null,
    val settings: HostSettings,
    /** Short, user-facing message (Polish) about the last notable event. */
    val notice: String? = null,
)

/**
 * Owns one sharing session at a time and turns the server's separate flows into a single
 * [HostSnapshot]. Both the Android service and the desktop window drive the same class.
 */
class HostCoordinator(
    private val scope: CoroutineScope,
    initialSettings: HostSettings,
    private val persistSettings: (HostSettings) -> Unit = {},
    private val lan: LanProbe = SystemLanProbe,
    private val onFileReceived: suspend (ReceivedFile) -> Unit = {},
) {
    private val state = MutableStateFlow(HostSnapshot(settings = initialSettings))
    val snapshot: StateFlow<HostSnapshot> = state.asStateFlow()

    private val mutex = Mutex()

    @Volatile
    private var server: OrangeServer? = null
    private var jobs: List<Job> = emptyList()
    private var past: List<TransferInfo> = emptyList()

    private val networkPoller: Job = scope.launch {
        while (isActive) {
            val ip = lan.bestAddress()
            state.update { it.copy(networkIp = ip) }
            delay(NETWORK_POLL_MS)
        }
    }

    /** Starts a session. Returns false (and sets a notice) if it could not start. */
    suspend fun start(mode: HostMode, files: List<FileSource> = emptyList()): Boolean = mutex.withLock {
        if (server != null) return false
        val settings = state.value.settings
        state.update {
            it.copy(phase = ServerPhase.STARTING, mode = mode, notice = null, files = emptyList(), active = emptyList())
        }
        if (mode == HostMode.RECEIVE && !settings.saveDir.isDirectory && !settings.saveDir.mkdirs()) {
            fail("Nie można utworzyć folderu zapisu.")
            return false
        }
        val config = ServerConfig(
            port = settings.port,
            allowDownload = mode == HostMode.SEND,
            allowUpload = mode == HostMode.RECEIVE,
            saveDir = if (mode == HostMode.RECEIVE) settings.saveDir else null,
            idleTimeoutMs = settings.idleMinutes * 60_000L,
        )
        val srv = OrangeServer(config, scope, lan = lan)
        files.forEach { srv.shares.add(it) }
        try {
            srv.start()
        } catch (e: ServerStartException) {
            fail(messageFor(e))
            return false
        }
        server = srv
        // Publish the running state right away; the collectors below only deliver later updates.
        val running = srv.status.value
        state.update { it.copy(status = running, phase = running.phase, files = srv.shares.files.value) }
        observe(srv)
        true
    }

    suspend fun stop() {
        val srv = server ?: return
        srv.stop(StopReason.USER)
        finishSession(srv, StopReason.USER)
    }

    fun addFiles(sources: List<FileSource>) {
        val srv = server ?: return
        sources.forEach { srv.shares.add(it) }
    }

    fun removeFile(id: String) {
        server?.shares?.remove(id)
    }

    fun cancelTransfer(id: String) {
        server?.tracker?.cancel(id)
    }

    fun dismissNotice() {
        state.update { it.copy(notice = null) }
    }

    fun updateSettings(port: Int, idleMinutes: Int, saveDir: File? = null) {
        val current = state.value.settings
        val next = current.copy(
            port = port.coerceIn(0, 65535),
            idleMinutes = idleMinutes.coerceIn(0, 24 * 60),
            saveDir = saveDir ?: current.saveDir,
        )
        state.update { it.copy(settings = next) }
        persistSettings(next)
    }

    /** Stops background polling. Call when the owning scope is going away. */
    fun close() {
        networkPoller.cancel()
    }

    // ---- internals -----------------------------------------------------------------------------

    private fun fail(message: String) {
        state.update {
            it.copy(phase = ServerPhase.STOPPED, mode = null, status = ServerStatus(), notice = message)
        }
    }

    private fun observe(srv: OrangeServer) {
        jobs = listOf(
            scope.launch {
                srv.status.collect { st ->
                    state.update { it.copy(status = st, phase = st.phase) }
                    if (st.phase == ServerPhase.STOPPED) {
                        scope.launch { finishSession(srv, st.lastStopReason) }
                    }
                }
            },
            scope.launch { srv.shares.files.collect { f -> state.update { it.copy(files = f) } } },
            scope.launch { srv.tracker.active.collect { a -> state.update { it.copy(active = a) } } },
            scope.launch {
                srv.tracker.history.collect { h -> state.update { it.copy(history = h + past) } }
            },
            scope.launch {
                srv.events.collect { event ->
                    when (event) {
                        is ServerEvent.DeviceJoined -> notice("Połączono urządzenie: ${event.label}")
                        is ServerEvent.FileReceived -> {
                            notice("Odebrano: ${event.name}")
                            scope.launch {
                                try {
                                    onFileReceived(ReceivedFile(event.file, event.relativePath, event.sizeBytes))
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    // Export problems must not kill the session; the file stays in the save folder.
                                }
                            }
                        }
                        ServerEvent.PinRotated -> notice("Kod został zmieniony po zbyt wielu błędnych próbach.")
                    }
                }
            },
        )
    }

    private suspend fun finishSession(srv: OrangeServer, reason: StopReason?) {
        mutex.withLock {
            if (server !== srv) return
            server = null
            jobs.forEach { it.cancel() }
            jobs = emptyList()
            past = (srv.tracker.history.value + past).take(HISTORY_LIMIT)
            val message = when (reason) {
                StopReason.IDLE_TIMEOUT -> "Zatrzymano z powodu braku aktywności."
                StopReason.NETWORK_LOST -> "Utracono połączenie Wi-Fi. Udostępnianie zatrzymano."
                StopReason.ERROR -> "Serwer zatrzymał się z powodu błędu."
                StopReason.USER, null -> null
            }
            state.update {
                it.copy(
                    phase = ServerPhase.STOPPED,
                    mode = null,
                    status = ServerStatus(lastStopReason = reason),
                    files = emptyList(),
                    active = emptyList(),
                    history = past,
                    notice = message ?: it.notice,
                )
            }
        }
    }

    private fun notice(text: String) {
        state.update { it.copy(notice = text) }
    }

    private fun messageFor(e: ServerStartException): String = when (e) {
        is ServerStartException.NoNetwork -> "Brak sieci Wi-Fi. Połącz się z Wi-Fi albo włącz hotspot."
        is ServerStartException.PortInUse -> "Port ${e.port} jest zajęty. Zmień port w ustawieniach."
        is ServerStartException.Failed -> "Nie udało się uruchomić serwera."
    }

    private companion object {
        const val NETWORK_POLL_MS = 3_000L
        const val HISTORY_LIMIT = 100
    }
}
