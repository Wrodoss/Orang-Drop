package app.orangedrop.core

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** SEND: this device serves its files. RECEIVE: this device shows a code and the other one uploads to it. */
enum class HostMode { SEND, RECEIVE }

data class HostSettings(
    val port: Int = 8080,
    /** Minutes without activity before the server stops itself. 0 = never. */
    val idleMinutes: Int = 15,
    val saveDir: File,
)

/** A file that finished arriving on this device (uploaded to us, or downloaded by us). */
data class ReceivedFile(val file: File, val relativePath: String, val sizeBytes: Long)

/** This device is connected to another one that shares files, and can download from it. */
data class RemoteSnapshot(
    val address: String,
    val connecting: Boolean,
    /** false when the other device is itself in "receive" mode and has nothing to download. */
    val canDownload: Boolean = true,
    val files: List<RemoteFile> = emptyList(),
)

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
    val remote: RemoteSnapshot? = null,
    /** Short, user-facing message (Polish) about the last notable event. */
    val notice: String? = null,
)

/**
 * Owns one session at a time — either hosting (server) or connected to another device (client) —
 * and turns the separate flows into a single [HostSnapshot]. Both the Android service and the
 * desktop window drive the same class.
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
    private val downloadMutex = Mutex()

    @Volatile
    private var server: OrangeServer? = null
    private var jobs: List<Job> = emptyList()

    @Volatile
    private var remote: RemoteClient? = null
    private var remoteJob: Job? = null

    private val hostActive = MutableStateFlow<List<TransferInfo>>(emptyList())
    private val hostHistory = MutableStateFlow<List<TransferInfo>>(emptyList())
    private val pastHistory = MutableStateFlow<List<TransferInfo>>(emptyList())
    private val clientTracker = TransferTracker()

    private val networkPoller: Job = scope.launch {
        while (isActive) {
            val ip = lan.bestAddress()
            state.update { it.copy(networkIp = ip) }
            delay(NETWORK_POLL_MS)
        }
    }

    private val transferMerger: Job = scope.launch {
        combine(
            hostActive, clientTracker.active, hostHistory, clientTracker.history, pastHistory,
        ) { hostRunning, clientRunning, hostDone, clientDone, earlier ->
            val history = (hostDone + clientDone + earlier)
                .sortedByDescending { it.finishedAtMs ?: 0L }
                .take(HISTORY_LIMIT)
            (hostRunning + clientRunning) to history
        }.collect { (active, history) ->
            state.update { it.copy(active = active, history = history) }
        }
    }

    // ---- hosting ------------------------------------------------------------------------------

    /** Starts hosting. Returns false (and sets a notice) if it could not start. */
    suspend fun start(mode: HostMode, files: List<FileSource> = emptyList()): Boolean = mutex.withLock {
        if (server != null || remote != null) return false
        val settings = state.value.settings
        state.update { it.copy(phase = ServerPhase.STARTING, mode = mode, notice = null, files = emptyList()) }
        if (mode == HostMode.RECEIVE && !settings.saveDir.isDirectory && !settings.saveDir.mkdirs()) {
            failStart("Nie można utworzyć folderu zapisu.")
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
            failStart(messageFor(e))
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

    // ---- connecting to another device ---------------------------------------------------------

    /** Signs in to another device by address + code (or a pasted join link). */
    suspend fun connectRemote(rawAddress: String, pin: String): Boolean {
        val client = RemoteClient(clientTracker)
        val allowed = mutex.withLock {
            if (server != null || remote != null) {
                false
            } else {
                remote = client
                true
            }
        }
        if (!allowed) return false

        state.update { it.copy(remote = RemoteSnapshot(rawAddress.trim(), connecting = true), notice = null) }
        val result = client.connect(rawAddress, pin)
        if (result !is ConnectResult.Ok) {
            mutex.withLock { if (remote === client) remote = null }
            state.update { it.copy(remote = null, notice = messageFor(result)) }
            return false
        }
        state.update { it.copy(remote = RemoteSnapshot(result.address, connecting = false)) }
        remoteJob = scope.launch { pollRemote(client) }
        return true
    }

    suspend fun disconnectRemote() {
        val client = remote ?: return
        endRemote(client, null)
    }

    /** Downloads the given files of the connected device, one after another. */
    fun downloadRemote(ids: List<String>) {
        val client = remote ?: return
        val wanted = state.value.remote?.files.orEmpty().filter { it.id in ids }
        if (wanted.isEmpty()) return
        scope.launch {
            downloadMutex.withLock {
                for (file in wanted) {
                    if (remote !== client) return@launch
                    when (val result = client.download(file, state.value.settings.saveDir)) {
                        is DownloadResult.Saved -> {
                            notice("Pobrano: ${file.name}")
                            try {
                                onFileReceived(result.received)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                // Export problems must not stop the queue; the file stays in the save folder.
                            }
                        }
                        is DownloadResult.Failed -> when (result.reason) {
                            "cancelled" -> Unit
                            "session_expired" -> {
                                endRemote(client, "Sesja wygasła. Połącz się ponownie.")
                                return@launch
                            }
                            else -> notice("Nie udało się pobrać: ${file.name}")
                        }
                    }
                }
            }
        }
    }

    // ---- shared actions -----------------------------------------------------------------------

    fun cancelTransfer(id: String) {
        server?.tracker?.cancel(id)
        clientTracker.cancel(id)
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

    /** Stops background work. Call when the owning scope is going away. */
    fun close() {
        networkPoller.cancel()
        transferMerger.cancel()
        remoteJob?.cancel()
    }

    // ---- internals ----------------------------------------------------------------------------

    private fun failStart(message: String) {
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
            scope.launch { srv.tracker.active.collect { a -> hostActive.value = a } },
            scope.launch { srv.tracker.history.collect { h -> hostHistory.value = h } },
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
            pastHistory.value = (srv.tracker.history.value + pastHistory.value).take(HISTORY_LIMIT)
            hostHistory.value = emptyList()
            hostActive.value = emptyList()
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
                    notice = message ?: it.notice,
                )
            }
        }
    }

    private suspend fun pollRemote(client: RemoteClient) {
        var failures = 0
        while (scope.isActive && remote === client) {
            when (val result = client.listFiles()) {
                is ListResult.Ok -> {
                    failures = 0
                    state.update {
                        it.copy(remote = it.remote?.copy(files = result.files, canDownload = result.canDownload))
                    }
                }
                ListResult.SessionExpired -> {
                    endRemote(client, "Sesja wygasła. Połącz się ponownie.")
                    return
                }
                ListResult.Unreachable -> {
                    failures++
                    if (failures >= REMOTE_MAX_FAILURES) {
                        endRemote(client, "Utracono połączenie z drugim urządzeniem.")
                        return
                    }
                }
            }
            delay(REMOTE_POLL_MS)
        }
    }

    private suspend fun endRemote(client: RemoteClient, message: String?) {
        mutex.withLock {
            if (remote !== client) return
            remote = null
        }
        client.disconnect()
        clientTracker.cancelAll()
        state.update { it.copy(remote = null, notice = message ?: it.notice) }
        remoteJob?.cancel()
        remoteJob = null
    }

    private fun notice(text: String) {
        state.update { it.copy(notice = text) }
    }

    private fun messageFor(e: ServerStartException): String = when (e) {
        is ServerStartException.NoNetwork -> "Brak sieci Wi-Fi. Połącz się z Wi-Fi albo włącz hotspot."
        is ServerStartException.PortInUse -> "Port ${e.port} jest zajęty. Zmień port w ustawieniach."
        is ServerStartException.Failed -> "Nie udało się uruchomić serwera."
    }

    private fun messageFor(result: ConnectResult): String = when (result) {
        is ConnectResult.Ok -> ""
        ConnectResult.InvalidAddress -> "Nieprawidłowy adres. Wpisz np. 192.168.1.23:8080."
        ConnectResult.NeedsCode -> "Wpisz kod widoczny na drugim urządzeniu."
        ConnectResult.WrongPin -> "Nieprawidłowy kod. Sprawdź go na drugim urządzeniu."
        ConnectResult.InvalidLink -> "Ten link jest nieaktualny. Wpisz adres i kod."
        is ConnectResult.Locked -> "Za dużo prób. Spróbuj ponownie za ${result.retryAfterSeconds} s."
        ConnectResult.Unreachable ->
            "Nie można połączyć się. Sprawdź adres i czy oba urządzenia są w tej samej sieci Wi-Fi."
        ConnectResult.NotOrangeDrop -> "Pod tym adresem nie działa OrangeDrop."
    }

    private companion object {
        const val NETWORK_POLL_MS = 3_000L
        const val REMOTE_POLL_MS = 2_500L
        const val REMOTE_MAX_FAILURES = 3
        const val HISTORY_LIMIT = 100
    }
}
