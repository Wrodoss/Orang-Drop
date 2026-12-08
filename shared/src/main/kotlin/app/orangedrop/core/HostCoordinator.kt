package app.orangedrop.core

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
    /** Files queued in the current download batch and how many are finished (0/0 when idle). */
    val batchTotal: Int = 0,
    val batchDone: Int = 0,
    val testingSpeed: Boolean = false,
    /** Result of the last speed test, bytes per second. */
    val speedBytesPerSec: Long? = null,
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
    /** Devices on the network that are sharing files right now (only filled while discovery is on). */
    val devices: List<DiscoveredDevice> = emptyList(),
    /** Devices asking this one for access, waiting for Allow / Deny. */
    val requests: List<AccessRequest> = emptyList(),
    /** Devices this one remembers, so they connect without a prompt. */
    val trusted: List<TrustedDevice> = emptyList(),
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
    /** How this device is called on other screens ("Pixel 8", "KOMPUTER-JAN"). */
    private val deviceName: String = "Urządzenie",
    /** Where history, remembered devices and this device's id are kept between runs. */
    store: KeyValueStore = MemoryStore(),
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

    private val identity = DeviceIdentity(store)
    private val trusted = TrustedDevices(store)
    private val knownHosts = KnownHosts(store)
    private val historyStore = HistoryStore(store)

    private val hostActive = MutableStateFlow<List<TransferInfo>>(emptyList())
    private val hostHistory = MutableStateFlow<List<TransferInfo>>(emptyList())
    private val pastHistory = MutableStateFlow(historyStore.load())
    private val clientTracker = TransferTracker()
    private val announcer = DiscoveryAnnouncer(scope, identity.id)
    private val listener = DiscoveryListener(scope, ownId = { identity.id })

    private val networkPoller: Job = scope.launch {
        while (isActive) {
            val ip = lan.bestAddress()
            state.update { it.copy(networkIp = ip) }
            delay(NETWORK_POLL_MS)
        }
    }

    private val deviceCollector: Job = scope.launch {
        listener.found.collect { found -> state.update { it.copy(devices = found) } }
    }

    private val trustedCollector: Job = scope.launch {
        trusted.devices.collect { list -> state.update { it.copy(trusted = list) } }
    }

    private val transferMerger: Job = scope.launch {
        var lastSaved: List<TransferInfo>? = null
        combine(
            hostActive, clientTracker.active, hostHistory, clientTracker.history, pastHistory,
        ) { hostRunning, clientRunning, hostDone, clientDone, earlier ->
            val history = (hostDone + clientDone + earlier)
                .sortedByDescending { it.finishedAtMs ?: 0L }
                .take(HISTORY_LIMIT)
            (hostRunning + clientRunning) to history
        }.collect { (active, history) ->
            state.update { it.copy(active = active, history = history) }
            if (history != lastSaved) {
                lastSaved = history
                historyStore.save(history)
            }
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
        val baseConfig = ServerConfig(
            port = settings.port,
            allowDownload = mode == HostMode.SEND,
            allowUpload = mode == HostMode.RECEIVE,
            saveDir = if (mode == HostMode.RECEIVE) settings.saveDir else null,
            idleTimeoutMs = settings.idleMinutes * 60_000L,
        )
        // Preferred port first, then 8080, then any free port: a busy port should not stop the user.
        var started: OrangeServer? = null
        var lastError: ServerStartException? = null
        for (port in listOf(settings.port, 8080, 0).distinct()) {
            val candidate = OrangeServer(
                baseConfig.copy(port = port), scope, lan = lan, hostId = identity.id, trust = trusted,
            )
            files.forEach { candidate.shares.add(it) }
            try {
                candidate.start()
                started = candidate
                break
            } catch (e: ServerStartException.PortInUse) {
                lastError = e
            } catch (e: ServerStartException) {
                failStart(messageFor(e))
                return false
            }
        }
        val srv = started
        if (srv == null) {
            failStart(messageFor(lastError ?: ServerStartException.NoNetwork()))
            return false
        }
        server = srv
        // Publish the running state right away; the collectors below only deliver later updates.
        val running = srv.status.value
        val fellBack = settings.port != 0 && running.port != settings.port
        state.update {
            it.copy(
                status = running,
                phase = running.phase,
                files = srv.shares.files.value,
                notice = if (fellBack) "Port ${settings.port} był zajęty, użyto ${running.port}." else null,
            )
        }
        observe(srv)
        if (mode == HostMode.SEND && running.port != null) announcer.start(deviceName, running.port, sharing = true)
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

    fun removeFiles(ids: List<String>) {
        server?.shares?.removeAll(ids)
    }

    // ---- connecting to another device ---------------------------------------------------------

    /** Signs in to another device by address + code (or a pasted join link). */
    suspend fun connectRemote(rawAddress: String, pin: String): Boolean =
        runConnect(rawAddress) { it.connect(rawAddress, pin) }

    /** Signs in without a code: the other device's user taps Allow. */
    suspend fun connectRemoteByApproval(rawAddress: String): Boolean =
        runConnect(rawAddress) { it.connectByRequest(rawAddress, deviceName) }

    /** Connects to a device from the discovery list with one tap. */
    suspend fun connectDevice(deviceId: String): Boolean {
        val device = state.value.devices.firstOrNull { it.id == deviceId } ?: return false
        return connectRemoteByApproval("${device.host}:${device.port}")
    }

    /** Gives up waiting for the other device's approval. */
    fun cancelConnect() {
        remote?.cancelConnect()
    }

    /** Starts or stops listening for sharing devices (do it only while the receive screen is open). */
    fun setDiscovering(on: Boolean) {
        if (on) listener.start() else listener.stop()
    }

    /** The host's answer to a device that asked for access; [remember] lets that device in without asking next time. */
    fun answerAccess(id: String, allow: Boolean, remember: Boolean = false) {
        server?.answerAccess(id, allow, remember)
    }

    fun forgetTrusted(id: String) {
        trusted.forget(id)
    }

    /** Wipes the transfer history here and on disk. */
    fun clearHistory() {
        server?.tracker?.clearHistory()
        clientTracker.clearHistory()
        hostHistory.value = emptyList()
        pastHistory.value = emptyList()
    }

    private suspend fun runConnect(rawAddress: String, attempt: suspend (RemoteClient) -> ConnectResult): Boolean {
        val client = RemoteClient(clientTracker, knownHosts)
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
        val result = attempt(client)
        if (result !is ConnectResult.Ok) {
            mutex.withLock { if (remote === client) remote = null }
            state.update { it.copy(remote = null, notice = messageFor(result).ifEmpty { null }) }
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
        state.update { snap ->
            snap.copy(remote = snap.remote?.let { r -> r.copy(batchTotal = r.batchTotal + wanted.size) })
        }
        scope.launch {
            downloadMutex.withLock {
                for (file in wanted) {
                    if (remote !== client) return@launch
                    val result = client.download(file, state.value.settings.saveDir)
                    finishOneDownload(single = wanted.size == 1 && (state.value.remote?.batchTotal ?: 0) <= 1, name = file.name, ok = result is DownloadResult.Saved)
                    when (result) {
                        is DownloadResult.Saved -> {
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
                            "no_space" -> notice("Za mało miejsca, żeby pobrać: ${file.name}")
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

    /** Counts a finished file in the batch; when the batch ends it is reset and (for many files) summarised. */
    private fun finishOneDownload(single: Boolean, name: String, ok: Boolean) {
        var summary = 0
        state.update { snap ->
            summary = 0
            val r = snap.remote ?: return@update snap
            val done = r.batchDone + 1
            if (done >= r.batchTotal) {
                summary = r.batchTotal
                snap.copy(remote = r.copy(batchTotal = 0, batchDone = 0))
            } else {
                snap.copy(remote = r.copy(batchDone = done))
            }
        }
        if (summary > 1) notice("Pobrano $summary plików") else if (single && ok) notice("Pobrano: $name")
    }

    /** Measures the real speed to the connected device. */
    suspend fun runSpeedTest() {
        val client = remote ?: return
        state.update { snap -> snap.copy(remote = snap.remote?.copy(testingSpeed = true, speedBytesPerSec = null)) }
        val result = client.speedTest()
        state.update { snap -> snap.copy(remote = snap.remote?.copy(testingSpeed = false, speedBytesPerSec = result)) }
        if (result == null) notice("Test prędkości nie powiódł się.")
    }

    /** Disconnects one device from this host. */
    fun revokeSession(id: String) {
        server?.revokeSession(id)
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
        deviceCollector.cancel()
        trustedCollector.cancel()
        announcer.stop()
        listener.stop()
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
            scope.launch { srv.accessRequests.collect { r -> state.update { it.copy(requests = r) } } },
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
            announcer.stop()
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
                    requests = emptyList(),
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
        ConnectResult.Denied -> "Drugie urządzenie odrzuciło prośbę o dostęp."
        ConnectResult.TimedOut -> "Nikt nie zatwierdził na czas. Spróbuj ponownie."
        ConnectResult.Cancelled -> ""
        ConnectResult.UntrustedHost -> "Nie udało się zweryfikować urządzenia. Połącz się ponownie kodem."
    }

    private companion object {
        const val NETWORK_POLL_MS = 3_000L
        const val REMOTE_POLL_MS = 2_500L
        const val REMOTE_MAX_FAILURES = 3
        const val HISTORY_LIMIT = 100
    }
}

@Serializable
private data class StoredTransfer(
    val id: String,
    val name: String,
    val upload: Boolean,
    val total: Long? = null,
    val done: Long,
    val status: String,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val message: String? = null,
)

/** Keeps the finished transfers between runs (names and sizes only, on this device). */
private class HistoryStore(private val store: KeyValueStore) {
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): List<TransferInfo> = try {
        store.get(KEY)?.let { text ->
            json.decodeFromString<List<StoredTransfer>>(text).mapNotNull { t ->
                val status = runCatching { TransferStatus.valueOf(t.status) }.getOrNull()
                if (status == null || status == TransferStatus.ACTIVE) {
                    null
                } else {
                    TransferInfo(
                        id = t.id,
                        name = t.name,
                        direction = if (t.upload) TransferDirection.UPLOAD else TransferDirection.DOWNLOAD,
                        totalBytes = t.total,
                        doneBytes = t.done,
                        speedBytesPerSec = 0,
                        etaSeconds = null,
                        status = status,
                        startedAtMs = t.startedAt,
                        finishedAtMs = t.finishedAt,
                        message = t.message,
                    )
                }
            }
        } ?: emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    fun save(history: List<TransferInfo>) {
        val stored = history.filter { it.status != TransferStatus.ACTIVE }.take(LIMIT).map {
            StoredTransfer(
                it.id, it.name, it.direction == TransferDirection.UPLOAD, it.totalBytes, it.doneBytes,
                it.status.name, it.startedAtMs, it.finishedAtMs, it.message,
            )
        }
        try {
            store.put(KEY, json.encodeToString(stored))
        } catch (e: Exception) {
            // Persistence is best-effort.
        }
    }

    private companion object {
        const val KEY = "history"
        const val LIMIT = 100
    }
}
